package org.dynabot.mqtt;

import io.vertx.core.DeploymentOptions;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import io.vertx.mqtt.MqttServerOptions;
import org.dynabot.TestConfigs;
import org.dynabot.cluster.ClusterMessageRouter;
import org.dynabot.config.AppConfig;
import org.dynabot.retain.LocalRetainMessageStore;
import org.dynabot.retain.RetainMessageStore;
import org.dynabot.session.SessionManager;
import org.dynabot.subscription.SubscriptionManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.net.ServerSocket;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(VertxExtension.class)
class MqttServerOptionsAndSharedRetainTest {

    private static int findFreePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    @Test
    void configuresMqttServerOptionsAcrossListenersAndExposesAppConfigDefaults(Vertx vertx, VertxTestContext ctx)
            throws Exception {
        // Verify AppConfig defaults first
        AppConfig defaults = new AppConfig(TestConfigs.withTestSecurity(new JsonObject()));
        assertEquals(450, defaults.getIdleTimeoutSeconds());
        assertTrue(defaults.isReusePort());
        assertEquals(128, defaults.getMaxClientIdLength());
        assertEquals(1000, defaults.getMaxSubscriptionsPerClient());
        assertEquals(256, defaults.getOutboundWriteQueueHighWaterMark());
        assertEquals(100, defaults.getBackpressureDisconnectThreshold());
        assertEquals(10000, defaults.getRetainMaxEntries());
        assertEquals(64L * 1024L * 1024L, defaults.getRetainMaxPayloadBytes());
        assertEquals(86400L, defaults.getRetainTtlSeconds());

        int port = findFreePort();
        JsonObject cfg = new JsonObject().put("dynamq", new JsonObject()
                .put("server", new JsonObject()
                        .put("port", port)
                        .put("plaintext-enabled", true)
                        .put("idle-timeout-seconds", 120)
                        .put("reuse-port", false))
                .put("mqtt", new JsonObject()
                        .put("max-client-id-length", 64)
                        .put("max-message-size", 32768)
                        .put("max-subscriptions-per-client", 50)
                        .put("outbound-write-queue-high-water-mark", 32)
                        .put("backpressure-disconnect-threshold", 15)
                        .put("retain-max-entries", 500)
                        .put("retain-max-payload-bytes", 1048576)
                        .put("retain-ttl-seconds", 3600))
                .put("cluster", new JsonObject().put("enabled", false).put("node-name", "opts-node"))
                .put("redis", new JsonObject().put("enabled", false))
                .put("kafka", new JsonObject().put("enabled", false))
                .put("auth", new JsonObject().put("enabled", false)));

        AppConfig custom = new AppConfig(TestConfigs.withTestSecurity(cfg));
        assertEquals(120, custom.getIdleTimeoutSeconds());
        assertFalse(custom.isReusePort());
        assertEquals(64, custom.getMaxClientIdLength());
        assertEquals(50, custom.getMaxSubscriptionsPerClient());
        assertEquals(32, custom.getOutboundWriteQueueHighWaterMark());
        assertEquals(15, custom.getBackpressureDisconnectThreshold());
        assertEquals(500, custom.getRetainMaxEntries());
        assertEquals(1048576L, custom.getRetainMaxPayloadBytes());
        assertEquals(3600L, custom.getRetainTtlSeconds());

        MqttBrokerVerticle verticle = new MqttBrokerVerticle();
        vertx.deployVerticle(verticle, new DeploymentOptions().setConfig(TestConfigs.withTestSecurity(cfg)))
                .onComplete(ctx.succeeding(depId -> ctx.verify(() -> {
                    MqttServerOptions plain = verticle.buildPlaintextServerOptions();
                    assertEquals(64, plain.getMaxClientIdLength());
                    assertFalse(plain.isReusePort());
                    assertEquals(32768, plain.getMaxMessageSize());
                    assertEquals(10, plain.timeoutOnConnect());

                    MqttServerOptions ws = verticle.buildWebSocketServerOptions();
                    assertTrue(ws.isUseWebSocket());
                    assertEquals(64, ws.getMaxClientIdLength());
                    assertFalse(ws.isReusePort());
                    assertEquals(32768, ws.getMaxMessageSize());

                    vertx.undeploy(depId).onComplete(ar -> ctx.completeNow());
                })));
    }

    @Test
    void sharesSingleRetainMessageStoreAcrossMultipleBrokerVerticles(Vertx vertx, VertxTestContext ctx)
            throws Exception {
        int port = findFreePort();
        JsonObject raw = new JsonObject().put("dynamq", new JsonObject()
                .put("server", new JsonObject().put("port", port).put("plaintext-enabled", true))
                .put("cluster", new JsonObject().put("enabled", false).put("node-name", "shared-retain-node"))
                .put("redis", new JsonObject().put("enabled", false))
                .put("kafka", new JsonObject().put("enabled", false))
                .put("auth", new JsonObject().put("enabled", false)));
        JsonObject secured = TestConfigs.withTestSecurity(raw);
        AppConfig config = new AppConfig(secured);

        SessionManager sessionManager = SessionManager.create(vertx, config);
        SubscriptionManager subscriptionManager = SubscriptionManager.create(vertx, config);
        ClusterMessageRouter router = new ClusterMessageRouter(vertx, sessionManager, subscriptionManager, config);
        RetainMessageStore sharedRetainStore = new LocalRetainMessageStore(config);

        MqttBrokerVerticle v1 = new MqttBrokerVerticle(sessionManager, subscriptionManager, router, sharedRetainStore);
        MqttBrokerVerticle v2 = new MqttBrokerVerticle(sessionManager, subscriptionManager, router, sharedRetainStore);

        DeploymentOptions opts = new DeploymentOptions().setConfig(secured);
        vertx.deployVerticle(v1, opts)
                .compose(id1 -> vertx.deployVerticle(v2, opts).map(id2 -> new String[]{id1, id2}))
                .compose(ids -> sharedRetainStore.store("shared/topic", Buffer.buffer("hello"), 1)
                        .compose(v -> vertx.undeploy(ids[0]))
                        .compose(v -> sharedRetainStore.get("shared/topic"))
                        .map(opt -> new Object[]{ids[1], opt}))
                .onComplete(ctx.succeeding(result -> ctx.verify(() -> {
                    String id2 = (String) result[0];
                    @SuppressWarnings("unchecked")
                    java.util.Optional<org.dynabot.retain.RetainedMessage> opt =
                            (java.util.Optional<org.dynabot.retain.RetainedMessage>) result[1];
                    assertTrue(opt.isPresent(),
                            "Shared RetainMessageStore must remain available after one non-owning verticle stops");
                    assertEquals("hello", opt.get().getPayloadAsBuffer().toString());
                    router.stop();
                    vertx.undeploy(id2).onComplete(ar -> ctx.completeNow());
                })));
    }
}
