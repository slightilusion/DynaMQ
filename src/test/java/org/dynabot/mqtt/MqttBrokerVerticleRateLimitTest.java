package org.dynabot.mqtt;

import io.netty.handler.codec.mqtt.MqttConnectReturnCode;
import io.vertx.core.DeploymentOptions;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import io.vertx.mqtt.MqttClient;
import io.vertx.mqtt.MqttClientOptions;
import io.vertx.mqtt.MqttConnectionException;
import org.dynabot.config.AppConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.io.IOException;
import java.net.ServerSocket;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(VertxExtension.class)
class MqttBrokerVerticleRateLimitTest {

    @BeforeEach
    @AfterEach
    void resetSingleton() {
        ConnectionRateLimiter.resetSharedInstance();
    }

    private int findFreePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private JsonObject brokerConfig(int port, int maxConnections, int maxPerIp, int keepAliveMax, boolean authEnabled) {
        return new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("server", new JsonObject()
                                .put("port", port)
                                .put("max-connections", maxConnections)
                                .put("verticle-instances", 2)
                                .put("proxy-protocol-enabled", false))
                        .put("mqtt", new JsonObject()
                                .put("keep-alive-max", keepAliveMax))
                        .put("ssl", new JsonObject().put("enabled", false))
                        .put("websocket", new JsonObject().put("enabled", false))
                        .put("auth", new JsonObject()
                                .put("enabled", authEnabled)
                                .put("provider", "simple"))
                        .put("acl", new JsonObject().put("enabled", false))
                        .put("cluster", new JsonObject().put("enabled", false))
                        .put("redis", new JsonObject().put("enabled", false))
                        .put("kafka", new JsonObject().put("enabled", false))
                        .put("metrics", new JsonObject().put("enabled", false))
                        .put("admin", new JsonObject()
                                .put("rate-limit", new JsonObject()
                                        .put("enabled", true)
                                        .put("max-connections-per-ip", maxPerIp)
                                        .put("connect-rate-per-second", 100))));
    }

    private MqttClient createClient(Vertx vertx, String clientId, int keepAliveSeconds) {
        MqttClientOptions options = new MqttClientOptions()
                .setClientId(clientId)
                .setKeepAliveInterval(keepAliveSeconds)
                .setCleanSession(true)
                .setAutoKeepAlive(false);
        return MqttClient.create(vertx, options);
    }

    private Future<Void> awaitCondition(Vertx vertx, java.util.function.BooleanSupplier condition, long timeoutMs) {
        io.vertx.core.Promise<Void> promise = io.vertx.core.Promise.promise();
        long deadline = System.currentTimeMillis() + timeoutMs;
        vertx.setPeriodic(25, timerId -> {
            if (condition.getAsBoolean()) {
                vertx.cancelTimer(timerId);
                promise.tryComplete();
            } else if (System.currentTimeMillis() > deadline) {
                vertx.cancelTimer(timerId);
                promise.tryFail("Timed out waiting for condition");
            }
        });
        return promise.future();
    }

    @Test
    void multipleVerticlesShareLimiterAndReleaseSlotsIdempotentlyOnDisconnect(Vertx vertx, VertxTestContext testContext)
            throws Exception {
        int port = findFreePort();
        JsonObject config = brokerConfig(port, 2, 2, 300, false);

        DeploymentOptions options = new DeploymentOptions()
                .setInstances(2)
                .setConfig(org.dynabot.TestConfigs.withTestSecurity(config));

        vertx.deployVerticle(MqttBrokerVerticle.class.getName(), options)
                .compose(deploymentId -> {
                    ConnectionRateLimiter limiter = ConnectionRateLimiter.getSharedInstance(new AppConfig(org.dynabot.TestConfigs.withTestSecurity(config)));
                    MqttClient c1 = createClient(vertx, "client-1", 60);
                    MqttClient c2 = createClient(vertx, "client-2", 60);
                    MqttClient c3 = createClient(vertx, "client-3", 60);

                    // Connect 2 clients across the 2 verticle instances
                    return c1.connect(port, "127.0.0.1")
                            .compose(ack -> c2.connect(port, "127.0.0.1"))
                            .compose(ack -> {
                                // 3rd client must be rejected because both verticles share the same limit of 2
                                assertEquals(2, limiter.getTotalConnections());
                                return c3.connect(port, "127.0.0.1")
                                        .compose(
                                                ok -> Future.failedFuture("Expected 3rd client to be rejected"),
                                                err -> {
                                                    assertInstanceOf(MqttConnectionException.class, err);
                                                    assertEquals(MqttConnectReturnCode.CONNECTION_REFUSED_SERVER_UNAVAILABLE,
                                                            ((MqttConnectionException) err).code());
                                                    return Future.succeededFuture();
                                                });
                            })
                            // Gracefully disconnect c1 (triggers both disconnectHandler and closeHandler)
                            .compose(v -> c1.disconnect())
                            .compose(v -> awaitCondition(vertx,
                                    () -> limiter.getTotalConnections() == 1
                                            && limiter.getConnectionCount("127.0.0.1") == 1,
                                    3000))
                            // Now c3 should succeed since c1 released its slot exactly once
                            .compose(v -> c3.connect(port, "127.0.0.1"))
                            .compose(ack -> {
                                assertEquals(2, limiter.getTotalConnections());
                                assertEquals(2, limiter.getConnectionCount("127.0.0.1"));
                                return c2.disconnect().compose(v -> c3.disconnect());
                            })
                            .compose(v -> awaitCondition(vertx,
                                    () -> limiter.getTotalConnections() == 0
                                            && limiter.getConnectionCount("127.0.0.1") == 0,
                                    3000))
                            .compose(v -> vertx.undeploy(deploymentId));
                })
                .onComplete(testContext.succeedingThenComplete());

        assertTrue(testContext.awaitCompletion(15, TimeUnit.SECONDS));
    }

    @Test
    void connectFailureReleasesRateLimiterSlot(Vertx vertx, VertxTestContext testContext) throws Exception {
        int port = findFreePort();
        // Limit of 1 connection total and keep-alive-max of 60
        JsonObject config = brokerConfig(port, 1, 1, 60, false);

        vertx.deployVerticle(MqttBrokerVerticle.class.getName(), new DeploymentOptions().setConfig(org.dynabot.TestConfigs.withTestSecurity(config)))
                .compose(deploymentId -> {
                    ConnectionRateLimiter limiter = ConnectionRateLimiter.getSharedInstance(new AppConfig(org.dynabot.TestConfigs.withTestSecurity(config)));

                    // First client has invalid keep-alive (120 > 60) -> ConnectHandler fails
                    MqttClient invalidClient = createClient(vertx, "client-invalid-ka", 120);
                    MqttClient validClient = createClient(vertx, "client-valid-ka", 30);

                    return invalidClient.connect(port, "127.0.0.1")
                            .compose(
                                    ok -> Future.failedFuture("Expected invalid keep-alive to be rejected"),
                                    err -> Future.succeededFuture())
                            .compose(v -> awaitCondition(vertx,
                                    () -> limiter.getTotalConnections() == 0
                                            && limiter.getConnectionCount("127.0.0.1") == 0,
                                    3000))
                            // Valid client must succeed because failed connect released the slot
                            .compose(v -> validClient.connect(port, "127.0.0.1"))
                            .compose(ack -> {
                                assertEquals(1, limiter.getTotalConnections());
                                return validClient.disconnect();
                            })
                            .compose(v -> awaitCondition(vertx, () -> limiter.getTotalConnections() == 0, 3000))
                            .compose(v -> vertx.undeploy(deploymentId));
                })
                .onComplete(testContext.succeedingThenComplete());

        assertTrue(testContext.awaitCompletion(15, TimeUnit.SECONDS));
    }

    @Test
    void authFailureReleasesRateLimiterSlot(Vertx vertx, VertxTestContext testContext) throws Exception {
        int port = findFreePort();
        JsonObject config = brokerConfig(port, 1, 1, 300, true);
        config.getJsonObject("dynamq").getJsonObject("auth")
                .put("bcrypt-cost", 4)
                .put("simple", new JsonObject()
                        .put("users", new io.vertx.core.json.JsonArray()
                                .add(new JsonObject().put("username", "valid")
                                        .put("password-hash", new org.dynabot.auth.PasswordHasher(4).hash("secret")))));

        vertx.deployVerticle(MqttBrokerVerticle.class.getName(), new DeploymentOptions().setConfig(org.dynabot.TestConfigs.withTestSecurity(config)))
                .compose(deploymentId -> {
                    ConnectionRateLimiter limiter = ConnectionRateLimiter.getSharedInstance(new AppConfig(org.dynabot.TestConfigs.withTestSecurity(config)));

                    MqttClient badAuthClient = MqttClient.create(vertx, new MqttClientOptions()
                            .setClientId("client-bad-auth")
                            .setKeepAliveInterval(60)
                            .setCleanSession(true)
                            .setAutoKeepAlive(false)
                            .setUsername("valid")
                            .setPassword("wrong"));

                    MqttClient goodAuthClient = MqttClient.create(vertx, new MqttClientOptions()
                            .setClientId("client-good-auth")
                            .setKeepAliveInterval(60)
                            .setCleanSession(true)
                            .setAutoKeepAlive(false)
                            .setUsername("valid")
                            .setPassword("secret"));

                    return badAuthClient.connect(port, "127.0.0.1")
                            .compose(
                                    ok -> Future.failedFuture("Expected bad auth to be rejected"),
                                    err -> {
                                        assertInstanceOf(MqttConnectionException.class, err);
                                        assertEquals(MqttConnectReturnCode.CONNECTION_REFUSED_BAD_USER_NAME_OR_PASSWORD,
                                                ((MqttConnectionException) err).code());
                                        return Future.succeededFuture();
                                    })
                            .compose(v -> awaitCondition(vertx,
                                    () -> limiter.getTotalConnections() == 0
                                            && limiter.getConnectionCount("127.0.0.1") == 0,
                                    3000))
                            .compose(v -> goodAuthClient.connect(port, "127.0.0.1"))
                            .compose(ack -> {
                                assertEquals(1, limiter.getTotalConnections());
                                return goodAuthClient.disconnect();
                            })
                            .compose(v -> awaitCondition(vertx, () -> limiter.getTotalConnections() == 0, 3000))
                            .compose(v -> vertx.undeploy(deploymentId));
                })
                .onComplete(testContext.succeedingThenComplete());

        assertTrue(testContext.awaitCompletion(15, TimeUnit.SECONDS));
    }

    @Test
    void forceDisconnectAndVerticleStopReleaseSlots(Vertx vertx, VertxTestContext testContext) throws Exception {
        int port = findFreePort();
        JsonObject config = brokerConfig(port, 2, 2, 300, false);

        vertx.deployVerticle(MqttBrokerVerticle.class.getName(), new DeploymentOptions().setConfig(org.dynabot.TestConfigs.withTestSecurity(config)))
                .compose(deploymentId -> {
                    ConnectionRateLimiter limiter = ConnectionRateLimiter.getSharedInstance(new AppConfig(org.dynabot.TestConfigs.withTestSecurity(config)));
                    MqttClient c1 = createClient(vertx, "force-client-1", 60);
                    MqttClient c2 = createClient(vertx, "stop-client-2", 60);

                    return c1.connect(port, "127.0.0.1")
                            .compose(ack -> c2.connect(port, "127.0.0.1"))
                            .compose(ack -> {
                                assertEquals(2, limiter.getTotalConnections());
                                // Trigger cluster force-disconnect via Event Bus for c1
                                vertx.eventBus().publish("mqtt.disconnect.force-client-1", "duplicate");
                                return awaitCondition(vertx,
                                        () -> limiter.getTotalConnections() == 1
                                                && limiter.getConnectionCount("127.0.0.1") == 1,
                                        3000);
                            })
                            // Undeploy verticle while c2 is still connected -> stop() must release c2's slot
                            .compose(v -> vertx.undeploy(deploymentId))
                            .compose(v -> awaitCondition(vertx,
                                    () -> limiter.getTotalConnections() == 0
                                            && limiter.getConnectionCount("127.0.0.1") == 0,
                                    3000));
                })
                .onComplete(testContext.succeedingThenComplete());

        assertTrue(testContext.awaitCompletion(15, TimeUnit.SECONDS));
    }
}
