package org.dynabot.mqtt;

import io.netty.handler.codec.mqtt.MqttQoS;
import io.vertx.core.DeploymentOptions;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import io.vertx.mqtt.MqttClient;
import io.vertx.mqtt.MqttClientOptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(VertxExtension.class)
class MqttBrokerVerticleIntegrationTest {

    private int findFreePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private JsonObject brokerConfig(int port) {
        return new JsonObject().put("dynamq", new JsonObject()
                .put("server", new JsonObject().put("port", port))
                .put("mqtt", new JsonObject()
                        .put("max-inflight-messages", 20)
                        .put("max-queued-messages", 100)
                        .put("retry-interval-ms", 150L)
                        .put("max-retries", 3))
                .put("cluster", new JsonObject().put("enabled", false).put("node-name", "test-node"))
                .put("redis", new JsonObject().put("enabled", false))
                .put("kafka", new JsonObject().put("enabled", false))
                .put("auth", new JsonObject().put("enabled", false))
                .put("acl", new JsonObject().put("enabled", false)));
    }

    @Test
    void endToEndQoS2AndRetainFlagAcrossLiveClusterDirectAndRetainedPaths(Vertx vertx, VertxTestContext ctx) throws Exception {
        int port = findFreePort();
        DeploymentOptions options = new DeploymentOptions().setConfig(org.dynabot.TestConfigs.withTestSecurity(brokerConfig(port)));

        CopyOnWriteArrayList<String> liveEvents = new CopyOnWriteArrayList<>();
        CopyOnWriteArrayList<Boolean> liveRetainFlags = new CopyOnWriteArrayList<>();
        AtomicBoolean lateRetainedReceived = new AtomicBoolean(false);
        AtomicBoolean lateRetainFlag = new AtomicBoolean(false);

        vertx.deployVerticle(new MqttBrokerVerticle(), options)
                .compose(depId -> {
                    MqttClient sub = MqttClient.create(vertx, new MqttClientOptions().setClientId("e2e-sub").setCleanSession(true));
                    MqttClient pub = MqttClient.create(vertx, new MqttClientOptions().setClientId("e2e-pub").setCleanSession(true));

                    sub.publishHandler(msg -> {
                        liveEvents.add(msg.topicName() + ":" + msg.payload().toString(StandardCharsets.UTF_8) + ":qos=" + msg.qosLevel().value());
                        liveRetainFlags.add(msg.isRetain());
                    });

                    return sub.connect(port, "127.0.0.1")
                            .compose(ack -> sub.subscribe("room/#", 2))
                            .compose(subId -> pub.connect(port, "127.0.0.1"))
                            // 1) Live QoS 2 publish with retain=true
                            .compose(ack -> pub.publish("room/temp", Buffer.buffer("22C"), MqttQoS.EXACTLY_ONCE, false, true))
                            // 2) Cluster local publish consumer with retain=true and QoS 2
                            .compose(pubId -> {
                                vertx.eventBus().publish("mqtt.local.publish", new JsonObject()
                                        .put("topic", "room/cluster")
                                        .put("payload", "from-cluster".getBytes(StandardCharsets.UTF_8))
                                        .put("qos", 2)
                                        .put("retain", true)
                                        .put("excludeClientId", "other-client"));
                                // 3) Direct node delivery consumer with QoS 2
                                vertx.eventBus().publish("mqtt.deliver.test-node", new JsonObject()
                                        .put("clientId", "e2e-sub")
                                        .put("topic", "room/direct")
                                        .put("payload", "from-direct".getBytes(StandardCharsets.UTF_8))
                                        .put("qos", 2));
                                return io.vertx.core.Future.succeededFuture();
                            })
                            // 4) Late subscriber should receive retained message with retain=true at QoS 2
                            .compose(v -> {
                                io.vertx.core.Promise<Void> waitPromise = io.vertx.core.Promise.promise();
                                vertx.setTimer(250L, t -> {
                                    MqttClient lateSub = MqttClient.create(vertx,
                                            new MqttClientOptions().setClientId("e2e-late-sub").setCleanSession(true));
                                    lateSub.publishHandler(msg -> {
                                        if ("room/temp".equals(msg.topicName())) {
                                            lateRetainedReceived.set(true);
                                            lateRetainFlag.set(msg.isRetain());
                                        }
                                    });
                                    lateSub.connect(port, "127.0.0.1")
                                            .compose(ack -> lateSub.subscribe("room/temp", 2))
                                            .onSuccess(id -> vertx.setTimer(250L, t2 -> {
                                                ctx.verify(() -> {
                                                    assertTrue(liveEvents.contains("room/temp:22C:qos=2"),
                                                            "Live QoS 2 publish should complete: " + liveEvents);
                                                    assertTrue(liveEvents.contains("room/cluster:from-cluster:qos=2"),
                                                            "Cluster QoS 2 publish should complete: " + liveEvents);
                                                    assertTrue(liveEvents.contains("room/direct:from-direct:qos=2"),
                                                            "Direct node QoS 2 publish should complete: " + liveEvents);
                                                    assertTrue(liveRetainFlags.stream().noneMatch(Boolean::booleanValue),
                                                            "All live deliveries must have retain=false, got: " + liveRetainFlags);
                                                    assertTrue(lateRetainedReceived.get(),
                                                            "Late subscriber must receive retained QoS 2 message");
                                                    assertTrue(lateRetainFlag.get(),
                                                            "Retained delivery on subscribe must have retain=true");
                                                });
                                                lateSub.disconnect();
                                                sub.disconnect();
                                                pub.disconnect();
                                                waitPromise.complete();
                                            }))
                                            .onFailure(waitPromise::fail);
                                });
                                return waitPromise.future();
                            });
                })
                .onComplete(ctx.succeedingThenComplete());
    }

    @Test
    void inboundPubrelDoesNotCollideWithOutboundPendingQoS2SamePacketId(Vertx vertx, VertxTestContext ctx) throws Exception {
        int port = findFreePort();
        DeploymentOptions options = new DeploymentOptions().setConfig(org.dynabot.TestConfigs.withTestSecurity(brokerConfig(port)));

        CopyOnWriteArrayList<String> receivedByDual = new CopyOnWriteArrayList<>();

        vertx.deployVerticle(new MqttBrokerVerticle(), options)
                .compose(depId -> {
                    // Single client acting as both QoS 2 publisher AND QoS 2 subscriber on the same topic
                    // Both inbound and outbound packet IDs start at 1, exercising collision isolation!
                    MqttClient dual = MqttClient.create(vertx,
                            new MqttClientOptions().setClientId("dual-qos2").setCleanSession(true));

                    dual.publishHandler(msg -> receivedByDual.add(
                            msg.topicName() + ":" + msg.payload().toString(StandardCharsets.UTF_8) + ":qos=" + msg.qosLevel().value()));

                    return dual.connect(port, "127.0.0.1")
                            .compose(ack -> dual.subscribe("echo/qos2", 2))
                            .compose(subId -> dual.publish("echo/qos2", Buffer.buffer("ping-1"), MqttQoS.EXACTLY_ONCE, false, false))
                            .compose(pubId -> dual.publish("echo/qos2", Buffer.buffer("ping-2"), MqttQoS.EXACTLY_ONCE, false, false))
                            .compose(pubId2 -> {
                                io.vertx.core.Promise<Void> waitPromise = io.vertx.core.Promise.promise();
                                vertx.setTimer(300L, t -> {
                                    ctx.verify(() -> {
                                        assertEquals(2, receivedByDual.size(),
                                                "Both QoS 2 self-publishes must complete full handshake without packet ID collision: " + receivedByDual);
                                        assertTrue(receivedByDual.contains("echo/qos2:ping-1:qos=2"));
                                        assertTrue(receivedByDual.contains("echo/qos2:ping-2:qos=2"));
                                    });
                                    dual.disconnect();
                                    waitPromise.complete();
                                });
                                return waitPromise.future();
                            });
                })
                .onComplete(ctx.succeedingThenComplete());
    }
}
