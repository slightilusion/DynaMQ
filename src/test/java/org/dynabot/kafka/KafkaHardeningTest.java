package org.dynabot.kafka;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import io.vertx.kafka.client.consumer.KafkaConsumerRecord;
import io.vertx.kafka.client.producer.KafkaProducer;
import org.dynabot.config.AppConfig;
import org.dynabot.metrics.MetricsVerticle;
import org.dynabot.session.SessionManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(VertxExtension.class)
class KafkaHardeningTest {

    @Test
    void producerDefaultsEnforceAcksAllIdempotenceAndInFlightLimit() {
        AppConfig config = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("kafka", new JsonObject()
                                .put("enabled", true)
                                .put("bootstrap-servers", "localhost:9092")))));

        assertEquals("all", config.getKafkaProducerAcks());
        assertTrue(config.isKafkaProducerEnableIdempotence());
        assertEquals(5, config.getKafkaProducerMaxInFlightRequests());

        Map<String, String> producerConfig = KafkaPublisher.buildProducerConfig(config);
        assertEquals("all", producerConfig.get("acks"));
        assertEquals("true", producerConfig.get("enable.idempotence"));
        assertEquals("5", producerConfig.get("max.in.flight.requests.per.connection"));
    }

    @Test
    void publisherRejectsWithBackpressureMetricsWhenWriteQueueFull(Vertx vertx, VertxTestContext testContext)
            throws Throwable {
        AtomicBoolean writeQueueFull = new AtomicBoolean(true);
        AtomicBoolean sendCalled = new AtomicBoolean(false);

        @SuppressWarnings("unchecked")
        KafkaProducer<String, String> fakeProducer = (KafkaProducer<String, String>) Proxy.newProxyInstance(
                KafkaProducer.class.getClassLoader(),
                new Class<?>[] { KafkaProducer.class },
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "writeQueueFull":
                            return writeQueueFull.get();
                        case "send":
                            sendCalled.set(true);
                            return Future.succeededFuture(null);
                        case "flush":
                        case "close":
                            return Future.succeededFuture();
                        default:
                            return null;
                    }
                });

        AppConfig config = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("kafka", new JsonObject().put("enabled", true)))));

        long beforeGlobalMetric = MetricsVerticle.getKafkaBackpressureRejected();
        KafkaPublisher publisher = new KafkaPublisher(vertx, config, null, fakeProducer);

        publisher.publish("client-1", "sensors/temp", Buffer.buffer("42"))
                .onComplete(ar -> testContext.verify(() -> {
                    assertTrue(ar.failed(), "Publish must fail when writeQueueFull() is true");
                    assertTrue(ar.cause().getMessage().contains("backpressure"));
                    assertFalse(sendCalled.get(), "Producer send() must not be called when writeQueueFull() is true");
                    assertEquals(1L, publisher.getBackpressureRejectedCount());
                    assertEquals(beforeGlobalMetric + 1L, MetricsVerticle.getKafkaBackpressureRejected());
                    testContext.completeNow();
                }));

        assertTrue(testContext.awaitCompletion(5, TimeUnit.SECONDS));
    }

    @Test
    void commandConsumerDeliversCommandToOnlineClientViaEventBus(Vertx vertx, VertxTestContext testContext)
            throws Throwable {
        AppConfig config = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("cluster", new JsonObject().put("node-name", "node-1"))
                        .put("redis", new JsonObject().put("enabled", false))
                        .put("kafka", new JsonObject().put("enabled", true)))));

        SessionManager sessionManager = SessionManager.create(vertx, config);

        // Register listener simulating MqttBrokerVerticle's mqtt.deliver.<nodeId> consumer
        vertx.eventBus().<JsonObject>consumer("mqtt.deliver.node-1", msg -> testContext.verify(() -> {
            JsonObject body = msg.body();
            assertEquals("device-42", body.getString("clientId"));
            assertEquals("devices/device-42/cmd", body.getString("topic"));
            assertEquals("reboot", new String(body.getBinary("payload"), StandardCharsets.UTF_8));
            assertEquals(1, body.getInteger("qos"));
            testContext.completeNow();
        }));

        KafkaCommandConsumer consumer = new KafkaCommandConsumer(vertx, config, sessionManager, null);

        JsonObject command = new JsonObject()
                .put("clientId", "device-42")
                .put("topic", "devices/device-42/cmd")
                .put("payload", java.util.Base64.getEncoder().encodeToString("reboot".getBytes(StandardCharsets.UTF_8)))
                .put("qos", 1);

        @SuppressWarnings("unchecked")
        KafkaConsumerRecord<String, String> record = (KafkaConsumerRecord<String, String>) Proxy.newProxyInstance(
                KafkaConsumerRecord.class.getClassLoader(),
                new Class<?>[] { KafkaConsumerRecord.class },
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "topic":
                            return "dynamq.commands";
                        case "key":
                            return "device-42";
                        case "value":
                            return command.encode();
                        case "partition":
                            return 0;
                        case "offset":
                            return 1L;
                        default:
                            return null;
                    }
                });

        consumer.handleMessage(record);

        assertTrue(testContext.awaitCompletion(5, TimeUnit.SECONDS));
    }

    @Test
    void commandConsumerEnforcesOutboundBackpressureForLocalSession(Vertx vertx, VertxTestContext testContext)
            throws Throwable {
        MetricsVerticle.resetInMemoryMetrics();
        AppConfig config = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("cluster", new JsonObject().put("enabled", false).put("node-name", "node-1"))
                        .put("redis", new JsonObject().put("enabled", false))
                        .put("kafka", new JsonObject().put("enabled", true))
                        .put("mqtt", new JsonObject()
                                .put("max-inflight-messages", 1)
                                .put("max-queued-messages", 1)))));

        SessionManager sessionManager = SessionManager.create(vertx, config);
        java.util.List<String> published = new java.util.concurrent.CopyOnWriteArrayList<>();
        io.vertx.mqtt.MqttEndpoint endpoint = (io.vertx.mqtt.MqttEndpoint) Proxy.newProxyInstance(
                io.vertx.mqtt.MqttEndpoint.class.getClassLoader(),
                new Class<?>[] { io.vertx.mqtt.MqttEndpoint.class },
                (proxy, method, args) -> switch (method.getName()) {
                    case "clientIdentifier" -> "local-dev";
                    case "isConnected" -> true;
                    case "publish" -> {
                        published.add((String) args[0]);
                        yield Future.succeededFuture(1);
                    }
                    default -> null;
                });

        org.dynabot.session.ClientSession session = org.dynabot.session.ClientSession.builder()
                .clientId("local-dev")
                .cleanSession(true)
                .endpoint(endpoint)
                .context(vertx.getOrCreateContext())
                .build();
        session.ensureInitialized();
        sessionManager.updateSession(session);

        KafkaCommandConsumer consumer = new KafkaCommandConsumer(vertx, config, sessionManager, null);

        for (int i = 1; i <= 3; i++) {
            JsonObject cmd = new JsonObject()
                    .put("clientId", "local-dev")
                    .put("topic", "cmd/" + i)
                    .put("payload", java.util.Base64.getEncoder().encodeToString(("p" + i).getBytes(StandardCharsets.UTF_8)))
                    .put("qos", 1);
            @SuppressWarnings("unchecked")
            KafkaConsumerRecord<String, String> rec = (KafkaConsumerRecord<String, String>) Proxy.newProxyInstance(
                    KafkaConsumerRecord.class.getClassLoader(),
                    new Class<?>[] { KafkaConsumerRecord.class },
                    (proxy, method, args) -> switch (method.getName()) {
                        case "topic" -> "dynamq.commands";
                        case "key" -> "local-dev";
                        case "value" -> cmd.encode();
                        case "partition" -> 0;
                        case "offset" -> 1L;
                        default -> null;
                    });
            consumer.handleMessage(rec);
        }

        vertx.setTimer(150, id -> testContext.verify(() -> {
            assertEquals(1, published.size(), "Inflight cap=1 should allow only 1 immediate QoS 1 publish");
            assertEquals(1, session.getPendingQueue().size(), "Second QoS 1 message should be queued");
            assertEquals(1L, MetricsVerticle.getMessagesDropped(), "Third QoS 1 message should be dropped when queue full");
            testContext.completeNow();
        }));

        assertTrue(testContext.awaitCompletion(5, TimeUnit.SECONDS));
    }

    @Test
    void commandConsumerStartStopAndIdempotentCloseLifecycle(Vertx vertx, VertxTestContext testContext)
            throws Throwable {
        java.util.concurrent.atomic.AtomicInteger subscribeCalls = new java.util.concurrent.atomic.AtomicInteger(0);
        java.util.concurrent.atomic.AtomicInteger closeCalls = new java.util.concurrent.atomic.AtomicInteger(0);
        java.util.concurrent.atomic.AtomicReference<java.util.Set<String>> subscribedTopics =
                new java.util.concurrent.atomic.AtomicReference<>();

        @SuppressWarnings("unchecked")
        io.vertx.kafka.client.consumer.KafkaConsumer<String, String> fakeConsumer =
                (io.vertx.kafka.client.consumer.KafkaConsumer<String, String>) Proxy.newProxyInstance(
                        io.vertx.kafka.client.consumer.KafkaConsumer.class.getClassLoader(),
                        new Class<?>[] { io.vertx.kafka.client.consumer.KafkaConsumer.class },
                        (proxy, method, args) -> switch (method.getName()) {
                            case "handler", "exceptionHandler" -> proxy;
                            case "subscribe" -> {
                                subscribeCalls.incrementAndGet();
                                subscribedTopics.set((java.util.Set<String>) args[0]);
                                yield Future.succeededFuture();
                            }
                            case "close" -> {
                                closeCalls.incrementAndGet();
                                yield Future.succeededFuture();
                            }
                            default -> null;
                        });

        AppConfig config = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("redis", new JsonObject().put("enabled", false))
                        .put("kafka", new JsonObject()
                                .put("enabled", true)
                                .put("topic-prefix", "iot.")))));
        SessionManager sessionManager = SessionManager.create(vertx, config);

        KafkaCommandConsumer consumer = new KafkaCommandConsumer(vertx, config, sessionManager, fakeConsumer);
        assertFalse(consumer.isRunning());

        consumer.start()
                .compose(v -> {
                    testContext.verify(() -> {
                        assertTrue(consumer.isRunning());
                        assertEquals(1, subscribeCalls.get());
                        assertTrue(subscribedTopics.get().contains("dynamq.commands"));
                        assertTrue(subscribedTopics.get().contains("iot.commands"));
                    });
                    // Calling start() a second time is a no-op
                    return consumer.start();
                })
                .compose(v -> {
                    testContext.verify(() -> assertEquals(1, subscribeCalls.get()));
                    return consumer.stop();
                })
                .compose(v -> {
                    testContext.verify(() -> {
                        assertFalse(consumer.isRunning());
                        assertEquals(1, closeCalls.get());
                    });
                    // Calling stop() a second time is idempotent
                    return consumer.stop();
                })
                .onComplete(testContext.succeeding(v -> testContext.verify(() -> {
                    assertEquals(1, closeCalls.get(), "close() must only be called once");
                    testContext.completeNow();
                })));

        assertTrue(testContext.awaitCompletion(5, TimeUnit.SECONDS));
    }

    @Test
    void commandConsumerTracksFailedCommandsOnInvalidPayload(Vertx vertx) {
        MetricsVerticle.resetInMemoryMetrics();
        AppConfig config = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("redis", new JsonObject().put("enabled", false))
                        .put("kafka", new JsonObject().put("enabled", true)))));
        SessionManager sessionManager = SessionManager.create(vertx, config);
        KafkaCommandConsumer consumer = new KafkaCommandConsumer(vertx, config, sessionManager, null);

        @SuppressWarnings("unchecked")
        KafkaConsumerRecord<String, String> badRecord = (KafkaConsumerRecord<String, String>) Proxy.newProxyInstance(
                KafkaConsumerRecord.class.getClassLoader(),
                new Class<?>[] { KafkaConsumerRecord.class },
                (proxy, method, args) -> switch (method.getName()) {
                    case "topic" -> "dynamq.commands";
                    case "value" -> "not-json";
                    case "partition" -> 0;
                    case "offset" -> 1L;
                    default -> null;
                });

        consumer.handleMessage(badRecord);
        assertEquals(1L, consumer.getCommandsReceived());
        assertEquals(1L, consumer.getCommandsFailed());
        assertEquals(1L, MetricsVerticle.getKafkaCommandsReceived());
        assertEquals(1L, MetricsVerticle.getKafkaCommandsFailed());
    }
}
