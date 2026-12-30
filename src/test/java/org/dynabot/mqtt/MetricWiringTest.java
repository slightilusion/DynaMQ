package org.dynabot.mqtt;

import io.micrometer.prometheus.PrometheusConfig;
import io.micrometer.prometheus.PrometheusMeterRegistry;
import io.netty.handler.codec.mqtt.MqttQoS;
import io.vertx.core.DeploymentOptions;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import io.vertx.mqtt.MqttClient;
import io.vertx.mqtt.MqttClientOptions;
import org.dynabot.metrics.MetricsVerticle;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.net.ServerSocket;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(VertxExtension.class)
class MetricWiringTest {

    private int mqttPort;
    private PrometheusMeterRegistry registry;

    @BeforeEach
    void setUp() throws Exception {
        ConnectionRateLimiter.resetSharedInstance();
        MetricsVerticle.resetInMemoryMetrics();
        registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        MetricsVerticle.registerMetrics(registry);
        try (ServerSocket socket = new ServerSocket(0)) {
            mqttPort = socket.getLocalPort();
        }
    }

    @org.junit.jupiter.api.AfterEach
    void tearDown() {
        ConnectionRateLimiter.resetSharedInstance();
    }

    @Test
    void testFanOutCountingSubscriptionDecrementAndLatencyTimer(Vertx vertx, VertxTestContext testContext) throws Throwable {
        JsonObject config = new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("server", new JsonObject().put("port", mqttPort).put("verticle-instances", 1))
                        .put("cluster", new JsonObject().put("enabled", false).put("node-name", "broker-test"))
                        .put("redis", new JsonObject().put("enabled", false))
                        .put("kafka", new JsonObject().put("enabled", false))
                        .put("auth", new JsonObject().put("enabled", false))
                        .put("acl", new JsonObject().put("enabled", false))
                        .put("admin", new JsonObject()
                                .put("rate-limit", new JsonObject().put("enabled", false))));

        MqttClient sub1 = MqttClient.create(vertx, new MqttClientOptions().setClientId("sub-1"));
        MqttClient sub2 = MqttClient.create(vertx, new MqttClientOptions().setClientId("sub-2"));
        MqttClient sub3 = MqttClient.create(vertx, new MqttClientOptions().setClientId("sub-3"));
        MqttClient pub = MqttClient.create(vertx, new MqttClientOptions().setClientId("pub-1"));

        CountDownLatch subAckLatch = new CountDownLatch(3);
        sub1.subscribeCompletionHandler(msg -> subAckLatch.countDown());
        sub2.subscribeCompletionHandler(msg -> subAckLatch.countDown());
        sub3.subscribeCompletionHandler(msg -> subAckLatch.countDown());

        CountDownLatch unsubAckLatch = new CountDownLatch(1);
        sub1.unsubscribeCompletionHandler(msgId -> unsubAckLatch.countDown());

        CountDownLatch deliveredLatch = new CountDownLatch(3);
        sub1.publishHandler(msg -> deliveredLatch.countDown());
        sub2.publishHandler(msg -> deliveredLatch.countDown());
        sub3.publishHandler(msg -> deliveredLatch.countDown());

        vertx.deployVerticle(new MqttBrokerVerticle(), new DeploymentOptions().setConfig(org.dynabot.TestConfigs.withTestSecurity(config)))
                .compose(id -> Future.all(
                        sub1.connect(mqttPort, "127.0.0.1"),
                        sub2.connect(mqttPort, "127.0.0.1"),
                        sub3.connect(mqttPort, "127.0.0.1"),
                        pub.connect(mqttPort, "127.0.0.1")
                ))
                .compose(v -> Future.all(
                        sub1.subscribe("sensors/temp", 0),
                        sub2.subscribe("sensors/temp", 0),
                        sub3.subscribe("sensors/#", 0)
                ))
                .compose(v -> vertx.executeBlocking(() -> {
                    assertTrue(subAckLatch.await(5, TimeUnit.SECONDS), "All 3 SUBACKs should arrive");
                    return null;
                }))
                .compose(v -> {
                    testContext.verify(() -> assertEquals(3, MetricsVerticle.getSubscriptionCount()));
                    return pub.publish("sensors/temp", Buffer.buffer("23.5"), MqttQoS.AT_MOST_ONCE, false, false);
                })
                .compose(v -> {
                    // Wait for all 3 subscribers to receive the fan-out message
                    return vertx.executeBlocking(() -> {
                        assertTrue(deliveredLatch.await(5, TimeUnit.SECONDS), "All 3 subscribers should receive message");
                        return null;
                    });
                })
                .compose(v -> {
                    testContext.verify(() -> {
                        assertEquals(1, MetricsVerticle.getMessagesReceived(), "One inbound PUBLISH received");
                        assertEquals(3, MetricsVerticle.getMessagesSent(), "Fan-out to 3 subscribers increments sent by 3");
                        assertEquals(3.0, registry.get("dynamq.messages.sent.total").counter().count(), 0.001);
                        assertTrue(registry.get("dynamq.mqtt.publish.latency").timer().count() >= 1);
                    });
                    // Unsubscribe sub1 -> subscriptions should decrement to 2
                    return sub1.unsubscribe("sensors/temp");
                })
                .compose(v -> vertx.executeBlocking(() -> {
                    assertTrue(unsubAckLatch.await(5, TimeUnit.SECONDS), "UNSUBACK should arrive");
                    return null;
                }))
                .compose(v -> {
                    testContext.verify(() -> assertEquals(2, MetricsVerticle.getSubscriptionCount()));
                    // Disconnect sub2 and sub3 -> subscriptions should decrement to 0
                    return Future.all(sub2.disconnect(), sub3.disconnect(), sub1.disconnect(), pub.disconnect());
                })
                .onComplete(testContext.succeeding(v -> {
                    // Give broker a brief moment to process disconnect handlers
                    vertx.setTimer(300, tid -> testContext.verify(() -> {
                        assertEquals(0, MetricsVerticle.getSubscriptionCount(),
                                "Disconnecting all subscribers should decrement subscriptions to 0");
                        testContext.completeNow();
                    }));
                }));

        assertTrue(testContext.awaitCompletion(15, TimeUnit.SECONDS));
    }

    @Test
    void testRateLimitedConnectionIncrementsRejectedCounter(Vertx vertx, VertxTestContext testContext) throws Throwable {
        JsonObject config = new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("server", new JsonObject().put("port", mqttPort).put("verticle-instances", 1))
                        .put("cluster", new JsonObject().put("enabled", false).put("node-name", "rate-test"))
                        .put("redis", new JsonObject().put("enabled", false))
                        .put("kafka", new JsonObject().put("enabled", false))
                        .put("auth", new JsonObject().put("enabled", false))
                        .put("acl", new JsonObject().put("enabled", false))
                        .put("admin", new JsonObject()
                                .put("rate-limit", new JsonObject()
                                        .put("enabled", true)
                                        .put("max-connections-per-ip", 1)
                                        .put("connect-rate-per-second", 1))));

        MqttClient c1 = MqttClient.create(vertx, new MqttClientOptions().setClientId("c-1"));
        MqttClient c2 = MqttClient.create(vertx, new MqttClientOptions().setClientId("c-2"));

        vertx.deployVerticle(new MqttBrokerVerticle(), new DeploymentOptions().setConfig(org.dynabot.TestConfigs.withTestSecurity(config)))
                .compose(id -> c1.connect(mqttPort, "127.0.0.1"))
                .compose(ack -> c2.connect(mqttPort, "127.0.0.1")
                        .transform(ar -> Future.succeededFuture(ar.failed())))
                .onComplete(testContext.succeeding(secondRejected -> testContext.verify(() -> {
                    assertTrue(secondRejected, "Second connection exceeding rate limit should be rejected");
                    assertTrue(MetricsVerticle.getRejectedConnections() >= 1, "Rejected connections should increment");
                    assertTrue(registry.get("dynamq.connections.rejected").counter().count() >= 1.0);
                    c1.disconnect();
                    testContext.completeNow();
                })));

        assertTrue(testContext.awaitCompletion(10, TimeUnit.SECONDS));
    }
}
