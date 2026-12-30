package org.dynabot.mqtt;

import io.netty.handler.codec.mqtt.MqttConnectReturnCode;
import io.netty.handler.codec.mqtt.MqttQoS;
import io.vertx.core.DeploymentOptions;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import io.vertx.mqtt.MqttClient;
import io.vertx.mqtt.MqttClientOptions;
import io.vertx.mqtt.MqttConnectionException;
import org.dynabot.auth.PasswordHasher;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.net.ServerSocket;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(VertxExtension.class)
class MqttDefaultAuthAclIntegrationTest {

    private static int findFreePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private JsonObject baseSecureBrokerConfig(int port) {
        return new JsonObject().put("dynamq", new JsonObject()
                .put("server", new JsonObject()
                        .put("port", port)
                        .put("plaintext-enabled", true))
                .put("cluster", new JsonObject()
                        .put("enabled", false)
                        .put("node-name", "auth-acl-test-node"))
                .put("redis", new JsonObject().put("enabled", false))
                .put("kafka", new JsonObject().put("enabled", false))
                .put("metrics", new JsonObject().put("enabled", false))
                .put("admin", new JsonObject()
                        .put("auth", new JsonObject()
                                .put("enabled", true)
                                .put("api-key", "integration-test-admin-key-0123456789abcdef"))));
    }

    @Test
    void brokerFailsFastWhenSimpleAuthEnabledWithoutUsers(Vertx vertx, VertxTestContext testContext) throws Exception {
        int port = findFreePort();
        JsonObject cfg = baseSecureBrokerConfig(port);
        cfg.getJsonObject("dynamq")
                .put("auth", new JsonObject()
                        .put("enabled", true)
                        .put("provider", "simple")
                        .put("bcrypt-cost", 4)
                        .put("simple", new JsonObject().put("users", new JsonArray())));

        vertx.deployVerticle(new MqttBrokerVerticle(), new DeploymentOptions().setConfig(cfg))
                .onComplete(testContext.failing(err -> testContext.verify(() -> {
                    assertTrue(err.getMessage().contains("no valid users are configured"),
                            "Expected clear missing-users startup error, got: " + err.getMessage());
                    testContext.completeNow();
                })));
    }

    @Test
    void rejectsAnonymousConnectPreservesExistingSessionAndEnforcesDenyByDefaultAcl(
            Vertx vertx, VertxTestContext testContext) throws Exception {
        int port = findFreePort();
        PasswordHasher hasher = new PasswordHasher(4);
        String aliceHash = hasher.hash("alice-secret");
        String observerHash = hasher.hash("observer-secret");

        JsonObject cfg = baseSecureBrokerConfig(port);
        cfg.getJsonObject("dynamq")
                .put("auth", new JsonObject()
                        .put("enabled", true)
                        .put("provider", "simple")
                        .put("bcrypt-cost", 4)
                        .put("simple", new JsonObject()
                                .put("users", new JsonArray()
                                        .add(new JsonObject()
                                                .put("username", "alice")
                                                .put("password-hash", aliceHash))
                                        .add(new JsonObject()
                                                .put("username", "observer")
                                                .put("password-hash", observerHash)))))
                // Rely on default-allow=false; grant connect to alice and connect+subscribe to observer
                .put("acl", new JsonObject()
                        .put("enabled", true)
                        .put("provider", "simple")
                        .put("rules", new JsonArray()
                                .add(new JsonObject()
                                        .put("id", "allow-alice-connect")
                                        .put("username", "alice")
                                        .put("action", "connect")
                                        .put("allow", true)
                                        .put("priority", 10))
                                .add(new JsonObject()
                                        .put("id", "allow-observer-connect")
                                        .put("username", "observer")
                                        .put("action", "connect")
                                        .put("allow", true)
                                        .put("priority", 10))
                                .add(new JsonObject()
                                        .put("id", "allow-observer-sub")
                                        .put("username", "observer")
                                        .put("action", "subscribe")
                                        .put("topic", "audit/#")
                                        .put("allow", true)
                                        .put("priority", 10))));

        AtomicBoolean aliceDisconnected = new AtomicBoolean(false);
        AtomicReference<List<Integer>> aliceSubackLevels = new AtomicReference<>();
        CopyOnWriteArrayList<String> observerReceived = new CopyOnWriteArrayList<>();

        vertx.deployVerticle(new MqttBrokerVerticle(), new DeploymentOptions().setConfig(cfg))
                .compose(depId -> {
                    MqttClient observer = MqttClient.create(vertx, new MqttClientOptions()
                            .setClientId("observer-1")
                            .setCleanSession(true)
                            .setUsername("observer")
                            .setPassword("observer-secret"));
                    observer.publishHandler(msg -> observerReceived.add(msg.topicName()));

                    MqttClient alice = MqttClient.create(vertx, new MqttClientOptions()
                            .setClientId("alice-session")
                            .setCleanSession(true)
                            .setUsername("alice")
                            .setPassword("alice-secret"));
                    alice.closeHandler(v -> aliceDisconnected.set(true));
                    alice.subscribeCompletionHandler(suback -> aliceSubackLevels.set(suback.grantedQoSLevels()));

                    // Anonymous client attempting to hijack alice's clientId without credentials
                    MqttClient anon = MqttClient.create(vertx, new MqttClientOptions()
                            .setClientId("alice-session")
                            .setCleanSession(true));

                    return observer.connect(port, "127.0.0.1")
                            .compose(ack -> observer.subscribe("audit/#", 1))
                            .compose(subId -> alice.connect(port, "127.0.0.1"))
                            .compose(ack -> {
                                assertEquals(MqttConnectReturnCode.CONNECTION_ACCEPTED, ack.code());
                                return anon.connect(port, "127.0.0.1")
                                        .compose(
                                                ok -> Future.failedFuture("Anonymous CONNECT must be rejected"),
                                                err -> {
                                                    assertInstanceOf(MqttConnectionException.class, err);
                                                    MqttConnectionException mce = (MqttConnectionException) err;
                                                    assertEquals(
                                                            MqttConnectReturnCode.CONNECTION_REFUSED_BAD_USER_NAME_OR_PASSWORD,
                                                            mce.code());
                                                    return Future.succeededFuture();
                                                });
                            })
                            .compose(v -> {
                                // Alice must still be connected after anonymous hijack attempt
                                assertFalse(aliceDisconnected.get(),
                                        "Unauthenticated CONNECT must not disconnect existing session");
                                assertTrue(alice.isConnected());
                                // Alice has no subscribe ACL rule -> SUBACK must return 0x80 (128 / FAILURE)
                                return alice.subscribe("#", 1);
                            })
                            // Alice has no publish ACL rule -> PUBLISH must be denied and not delivered to observer
                            .compose(subId -> alice.publish("audit/verify/ping", Buffer.buffer("blocked"),
                                    MqttQoS.AT_LEAST_ONCE, false, false))
                            .compose(pubId -> {
                                io.vertx.core.Promise<Void> wait = io.vertx.core.Promise.promise();
                                vertx.setTimer(250, t -> {
                                    testContext.verify(() -> {
                                        assertFalse(aliceDisconnected.get(),
                                                "Existing authenticated session must remain connected");
                                        assertNotNull(aliceSubackLevels.get(), "Expected SUBACK for alice");
                                        assertEquals(List.of(MqttQoS.FAILURE.value()), aliceSubackLevels.get(),
                                                "SUBSCRIBE without matching ACL rule must return SUBACK failure 0x80");
                                        assertTrue(observerReceived.isEmpty(),
                                                "PUBLISH without matching ACL rule must be denied, got: " + observerReceived);
                                    });
                                    alice.disconnect();
                                    observer.disconnect();
                                    vertx.undeploy(depId).onComplete(ar -> wait.complete());
                                });
                                return wait.future();
                            });
                })
                .onComplete(testContext.succeedingThenComplete());
    }
}
