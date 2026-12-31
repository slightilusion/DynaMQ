package org.dynabot.mqtt;

import io.netty.handler.codec.mqtt.MqttQoS;
import io.vertx.core.DeploymentOptions;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import io.vertx.mqtt.MqttClient;
import io.vertx.mqtt.MqttClientOptions;
import org.dynabot.TestConfigs;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(VertxExtension.class)
class KeepAliveEnforcementIntegrationTest {

    private int findFreePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private JsonObject brokerConfig(int port, int idleTimeoutSeconds) {
        return TestConfigs.withTestSecurity(new JsonObject().put("dynamq", new JsonObject()
                .put("server", new JsonObject()
                        .put("port", port)
                        .put("plaintext-enabled", true)
                        .put("idle-timeout-seconds", idleTimeoutSeconds))
                .put("mqtt", new JsonObject()
                        .put("keep-alive-max", 300))
                .put("cluster", new JsonObject().put("enabled", false).put("node-name", "keepalive-test-node"))
                .put("redis", new JsonObject().put("enabled", false))
                .put("kafka", new JsonObject().put("enabled", false))
                .put("auth", new JsonObject().put("enabled", false))
                .put("acl", new JsonObject().put("enabled", false))));
    }

    @Test
    void silentClientWithKeepAlive2DisconnectsAfter3SecondsAndPublishesWill(Vertx vertx, VertxTestContext ctx)
            throws Exception {
        int port = findFreePort();
        // Use idleTimeoutSeconds=0 to also verify sweep runs even when global idle timeout is disabled
        DeploymentOptions options = new DeploymentOptions().setConfig(brokerConfig(port, 0));

        AtomicBoolean silentClientClosed = new AtomicBoolean(false);
        AtomicReference<Long> closedAtMillis = new AtomicReference<>();
        Promise<String> willReceived = Promise.promise();

        vertx.deployVerticle(new MqttBrokerVerticle(), options)
                .compose(depId -> {
                    MqttClient observer = MqttClient.create(vertx, new MqttClientOptions()
                            .setClientId("will-observer")
                            .setCleanSession(true)
                            .setKeepAliveInterval(30));

                    observer.publishHandler(msg -> {
                        if ("devices/silent-1/status".equals(msg.topicName())) {
                            willReceived.tryComplete(msg.payload().toString(StandardCharsets.UTF_8));
                        }
                    });

                    MqttClient silent = MqttClient.create(vertx, new MqttClientOptions()
                            .setClientId("silent-1")
                            .setCleanSession(true)
                            .setKeepAliveInterval(2)
                            .setAutoKeepAlive(false)
                            .setWillFlag(true)
                            .setWillTopic("devices/silent-1/status")
                            .setWillMessageBytes(Buffer.buffer("offline"))
                            .setWillQoS(1)
                            .setWillRetain(false));

                    silent.closeHandler(v -> {
                        silentClientClosed.set(true);
                        closedAtMillis.set(System.currentTimeMillis());
                    });

                    long[] connectedAt = new long[1];
                    return observer.connect(port, "127.0.0.1")
                            .compose(ack -> observer.subscribe("devices/silent-1/status", 1))
                            .compose(subId -> silent.connect(port, "127.0.0.1"))
                            .compose(ack -> {
                                connectedAt[0] = System.currentTimeMillis();
                                return willReceived.future().timeout(6, TimeUnit.SECONDS);
                            })
                            .compose(payload -> {
                                long elapsedMs = System.currentTimeMillis() - connectedAt[0];
                                ctx.verify(() -> {
                                    assertEquals("offline", payload);
                                    assertTrue(elapsedMs >= 2500L,
                                            "Should not disconnect before 1.5x keep-alive (3s), elapsed=" + elapsedMs);
                                    assertTrue(elapsedMs <= 5000L,
                                            "Should disconnect within ~1s after 1.5x keep-alive (3s), elapsed=" + elapsedMs);
                                });
                                observer.disconnect();
                                return vertx.undeploy(depId);
                            });
                })
                .onComplete(ctx.succeedingThenComplete());
    }

    @Test
    void clientSendingSubscribePingreqAndPubackStaysConnectedPastInitialTimeout(Vertx vertx, VertxTestContext ctx)
            throws Exception {
        int port = findFreePort();
        DeploymentOptions options = new DeploymentOptions().setConfig(brokerConfig(port, 450));

        AtomicBoolean clientClosed = new AtomicBoolean(false);

        vertx.deployVerticle(new MqttBrokerVerticle(), options)
                .compose(depId -> {
                    MqttClient client = MqttClient.create(vertx, new MqttClientOptions()
                            .setClientId("active-client")
                            .setCleanSession(true)
                            .setKeepAliveInterval(2)
                            .setAutoKeepAlive(false));

                    MqttClient helperPub = MqttClient.create(vertx, new MqttClientOptions()
                            .setClientId("helper-pub")
                            .setCleanSession(true)
                            .setKeepAliveInterval(30));

                    client.closeHandler(v -> clientClosed.set(true));

                    Promise<Void> scenarioDone = Promise.promise();

                    return client.connect(port, "127.0.0.1")
                            .compose(ack -> helperPub.connect(port, "127.0.0.1"))
                            .compose(ack -> {
                                // t = 1.5s: send SUBSCRIBE (resets 3s keep-alive window)
                                vertx.setTimer(1500L, t1 -> {
                                    if (clientClosed.get()) {
                                        scenarioDone.tryFail("Client disconnected prematurely before SUBSCRIBE");
                                        return;
                                    }
                                    client.subscribe("keepalive/test", 1)
                                            .onFailure(scenarioDone::tryFail)
                                            .onSuccess(subId -> {
                                                // t = 3.2s (past initial 3s timeout): trigger QoS 1 delivery so client sends PUBACK
                                                vertx.setTimer(1700L, t2 -> {
                                                    if (clientClosed.get()) {
                                                        scenarioDone.tryFail("Client disconnected despite SUBSCRIBE activity");
                                                        return;
                                                    }
                                                    helperPub.publish("keepalive/test", Buffer.buffer("ping"),
                                                                    MqttQoS.AT_LEAST_ONCE, false, false)
                                                            .onFailure(scenarioDone::tryFail)
                                                            .onSuccess(pubId -> {
                                                                // t = 4.9s: send PINGREQ
                                                                vertx.setTimer(1700L, t3 -> {
                                                                    if (clientClosed.get()) {
                                                                        scenarioDone.tryFail("Client disconnected despite PUBACK activity");
                                                                        return;
                                                                    }
                                                                    client.ping();
                                                                    // t = 6.2s: verify still connected well past initial 3s window
                                                                    vertx.setTimer(1300L, t4 -> {
                                                                        if (clientClosed.get()) {
                                                                            scenarioDone.tryFail("Client disconnected despite PINGREQ activity");
                                                                        } else {
                                                                            scenarioDone.tryComplete();
                                                                        }
                                                                    });
                                                                });
                                                            });
                                                });
                                            });
                                });
                                return scenarioDone.future();
                            })
                            .compose(v -> {
                                ctx.verify(() -> assertFalse(clientClosed.get(),
                                        "Active client must remain connected past initial 3s timeout"));
                                client.disconnect();
                                helperPub.disconnect();
                                return vertx.undeploy(depId);
                            });
                })
                .onComplete(ctx.succeedingThenComplete());
    }

    private Buffer buildConnectPacket(String clientId, int keepAliveSeconds) {
        byte[] clientIdBytes = clientId.getBytes(StandardCharsets.UTF_8);
        int remainingLength = 10 + 2 + clientIdBytes.length;
        Buffer buf = Buffer.buffer();
        // Fixed header: CONNECT (0x10), remaining length (< 128)
        buf.appendByte((byte) 0x10);
        buf.appendByte((byte) remainingLength);
        // Variable header: Protocol Name "MQTT", Level 4 (3.1.1), Flags (cleanSession=1 -> 0x02), Keep Alive
        buf.appendUnsignedShort(4);
        buf.appendString("MQTT");
        buf.appendByte((byte) 0x04);
        buf.appendByte((byte) 0x02);
        buf.appendUnsignedShort(keepAliveSeconds);
        // Payload: Client Identifier
        buf.appendUnsignedShort(clientIdBytes.length);
        buf.appendBytes(clientIdBytes);
        return buf;
    }

    @Test
    void keepAliveZeroClientRemainsConnectedWhenIdleTimeoutIsZero(Vertx vertx, VertxTestContext ctx)
            throws Exception {
        int port = findFreePort();
        DeploymentOptions options = new DeploymentOptions().setConfig(brokerConfig(port, 0));

        AtomicBoolean socketClosed = new AtomicBoolean(false);
        Promise<Buffer> connackPromise = Promise.promise();

        vertx.deployVerticle(new MqttBrokerVerticle(), options)
                .compose(depId -> vertx.createNetClient().connect(port, "127.0.0.1")
                        .compose(socket -> {
                            socket.closeHandler(v -> socketClosed.set(true));
                            socket.handler(connackPromise::tryComplete);
                            socket.write(buildConnectPacket("zero-ka-client", 0));
                            return connackPromise.future().timeout(3, TimeUnit.SECONDS)
                                    .compose(connack -> {
                                        ctx.verify(() -> {
                                            assertEquals(4, connack.length());
                                            assertEquals(0x20, connack.getByte(0) & 0xFF);
                                            assertEquals(0x00, connack.getByte(3) & 0xFF, "Expected CONNACK accepted");
                                        });
                                        Promise<Void> wait = Promise.promise();
                                        vertx.setTimer(2500L, t -> wait.complete());
                                        return wait.future();
                                    })
                                    .compose(v -> {
                                        ctx.verify(() -> assertFalse(socketClosed.get(),
                                                "Client with keepAlive=0 and idleTimeoutSeconds=0 must remain connected"));
                                        socket.close();
                                        return vertx.undeploy(depId);
                                    });
                        }))
                .onComplete(ctx.succeedingThenComplete());
    }

    @Test
    void keepAliveZeroFallsBackToGlobalIdleTimeoutWhenPositive(Vertx vertx, VertxTestContext ctx)
            throws Exception {
        int port = findFreePort();
        // Configure global idle timeout to 2 seconds; client connects with keepAlive=0
        DeploymentOptions options = new DeploymentOptions().setConfig(brokerConfig(port, 2));

        Promise<Buffer> connackPromise = Promise.promise();
        Promise<Void> closedPromise = Promise.promise();

        vertx.deployVerticle(new MqttBrokerVerticle(), options)
                .compose(depId -> vertx.createNetClient().connect(port, "127.0.0.1")
                        .compose(socket -> {
                            socket.closeHandler(v -> closedPromise.tryComplete());
                            socket.handler(connackPromise::tryComplete);
                            socket.write(buildConnectPacket("zero-ka-fallback-client", 0));
                            return connackPromise.future().timeout(3, TimeUnit.SECONDS)
                                    .compose(connack -> {
                                        ctx.verify(() -> assertEquals(0x00, connack.getByte(3) & 0xFF));
                                        return closedPromise.future().timeout(5, TimeUnit.SECONDS);
                                    })
                                    .compose(v -> vertx.undeploy(depId));
                        }))
                .onComplete(ctx.succeedingThenComplete());
    }
}
