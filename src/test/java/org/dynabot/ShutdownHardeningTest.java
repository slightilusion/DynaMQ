package org.dynabot;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.dynabot.cluster.NodeHealthMonitor;
import org.dynabot.config.AppConfig;
import org.dynabot.session.SessionManager;
import org.dynabot.testutil.FakeRedisSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(VertxExtension.class)
class ShutdownHardeningTest {

    @Test
    void nodeHealthMonitorStopReturnsFutureAndAwaitsRedisUnregistration(Vertx vertx, VertxTestContext testContext)
            throws Throwable {
        FakeRedisSupport.InMemoryRedis redis = new FakeRedisSupport.InMemoryRedis();
        AppConfig config = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("cluster", new JsonObject().put("node-name", "node-shutdown-test"))
                        .put("redis", new JsonObject().put("enabled", false)))));

        SessionManager sessionManager = SessionManager.create(vertx, config);
        NodeHealthMonitor monitor = new NodeHealthMonitor(vertx, config, sessionManager, redis.api());

        // Seed registration entries
        redis.api().set(List.of("dynamq:node:node-shutdown-test", "12345"));
        redis.api().sadd(List.of("dynamq:nodes:active", "node-shutdown-test"));
        assertTrue(redis.strings.containsKey("dynamq:node:node-shutdown-test"));
        assertTrue(redis.sets.get("dynamq:nodes:active").contains("node-shutdown-test"));

        Future<Void> stopFuture = monitor.stop();
        assertNotNull(stopFuture, "NodeHealthMonitor.stop() must return a non-null Future<Void>");

        stopFuture.onComplete(testContext.succeeding(v -> testContext.verify(() -> {
            assertFalse(redis.strings.containsKey("dynamq:node:node-shutdown-test"),
                    "Heartbeat key must be removed before stop() completes");
            assertFalse(redis.sets.get("dynamq:nodes:active").contains("node-shutdown-test"),
                    "Node must be removed from dynamq:nodes:active before stop() completes");
            testContext.completeNow();
        })));

        assertTrue(testContext.awaitCompletion(5, TimeUnit.SECONDS));
    }

    @Test
    void applicationShutdownAwaitsNodeHealthUnregistrationBeforeClosingVertx(VertxTestContext testContext)
            throws Throwable {
        Vertx dedicatedVertx = Vertx.vertx();
        FakeRedisSupport.InMemoryRedis redis = new FakeRedisSupport.InMemoryRedis();
        AppConfig config = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("cluster", new JsonObject().put("node-name", "node-app-shutdown"))
                        .put("redis", new JsonObject().put("enabled", false)))));

        SessionManager sessionManager = SessionManager.create(dedicatedVertx, config);
        NodeHealthMonitor monitor = new NodeHealthMonitor(dedicatedVertx, config, sessionManager, redis.api());

        redis.api().set(List.of("dynamq:node:node-app-shutdown", "99999"));
        redis.api().sadd(List.of("dynamq:nodes:active", "node-app-shutdown"));

        DynaMQApplication.shutdownAsync(dedicatedVertx, null, monitor, sessionManager, Collections.emptyList())
                .onComplete(testContext.succeeding(v -> testContext.verify(() -> {
                    assertFalse(redis.strings.containsKey("dynamq:node:node-app-shutdown"),
                            "Redis unregistration must complete during ordered shutdown");
                    assertFalse(redis.sets.get("dynamq:nodes:active").contains("node-app-shutdown"),
                            "Node must be removed from active nodes set during ordered shutdown");
                    testContext.completeNow();
                })));

        assertTrue(testContext.awaitCompletion(5, TimeUnit.SECONDS));
    }

    @Test
    void startKafkaCommandConsumerReturnsNullWhenDisabled(Vertx vertx) {
        AppConfig kafkaDisabled = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("redis", new JsonObject().put("enabled", false))
                        .put("kafka", new JsonObject().put("enabled", false)))));
        SessionManager sessionManager = SessionManager.create(vertx, kafkaDisabled);
        assertNull(DynaMQApplication.startKafkaCommandConsumer(vertx, kafkaDisabled, sessionManager, null),
                "KafkaCommandConsumer must not start when dynamq.kafka.enabled=false");

        AppConfig consumerDisabled = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("redis", new JsonObject().put("enabled", false))
                        .put("kafka", new JsonObject()
                                .put("enabled", true)
                                .put("consumer", new JsonObject().put("enabled", false))))));
        assertNull(DynaMQApplication.startKafkaCommandConsumer(vertx, consumerDisabled, sessionManager, null),
                "KafkaCommandConsumer must not start when dynamq.kafka.consumer.enabled=false");
    }

    @Test
    void startKafkaCommandConsumerWiresAclProvider(Vertx vertx) {
        AppConfig config = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("redis", new JsonObject().put("enabled", false))
                        .put("kafka", new JsonObject()
                                .put("enabled", true)
                                .put("consumer", new JsonObject().put("enabled", true))))));
        SessionManager sessionManager = SessionManager.create(vertx, config);
        org.dynabot.acl.AclProvider aclProvider = org.dynabot.acl.AclProvider.create(vertx, config);

        org.dynabot.kafka.KafkaCommandConsumer consumer = DynaMQApplication.startKafkaCommandConsumer(
                vertx, config, sessionManager, null, aclProvider);
        assertNotNull(consumer, "KafkaCommandConsumer must be created when Kafka consumer is enabled");
        assertSame(aclProvider, consumer.getAclProvider(),
                "startKafkaCommandConsumer must pass sharedAclProvider to KafkaCommandConsumer.create");
        consumer.stop();
    }

    @Test
    void applicationShutdownStopsKafkaCommandConsumerBeforeNodeHealthMonitor(VertxTestContext testContext)
            throws Throwable {
        Vertx dedicatedVertx = Vertx.vertx();
        FakeRedisSupport.InMemoryRedis redis = new FakeRedisSupport.InMemoryRedis();
        AppConfig config = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("cluster", new JsonObject().put("node-name", "node-kafka-shutdown"))
                        .put("redis", new JsonObject().put("enabled", false))
                        .put("kafka", new JsonObject().put("enabled", true)))));

        SessionManager sessionManager = SessionManager.create(dedicatedVertx, config);
        NodeHealthMonitor monitor = new NodeHealthMonitor(dedicatedVertx, config, sessionManager, redis.api());
        redis.api().set(List.of("dynamq:node:node-kafka-shutdown", "99999"));
        redis.api().sadd(List.of("dynamq:nodes:active", "node-kafka-shutdown"));

        java.util.concurrent.atomic.AtomicBoolean kafkaStopped = new java.util.concurrent.atomic.AtomicBoolean(false);
        org.dynabot.kafka.KafkaCommandConsumer mockConsumer =
                new org.dynabot.kafka.KafkaCommandConsumer(dedicatedVertx, config, sessionManager) {
                    @Override
                    public Future<Void> stop() {
                        kafkaStopped.set(true);
                        // Verify NodeHealthMonitor has NOT yet unregistered when KafkaCommandConsumer stops
                        assertTrue(redis.strings.containsKey("dynamq:node:node-kafka-shutdown"),
                                "KafkaCommandConsumer must stop before NodeHealthMonitor unregisters");
                        return Future.succeededFuture();
                    }
                };

        DynaMQApplication.shutdownAsync(dedicatedVertx, mockConsumer, monitor, sessionManager, Collections.emptyList())
                .onComplete(testContext.succeeding(v -> testContext.verify(() -> {
                    assertTrue(kafkaStopped.get(), "KafkaCommandConsumer.stop() must be invoked during shutdown");
                    assertFalse(redis.strings.containsKey("dynamq:node:node-kafka-shutdown"),
                            "NodeHealthMonitor must unregister after KafkaCommandConsumer stops");
                    testContext.completeNow();
                })));

        assertTrue(testContext.awaitCompletion(5, TimeUnit.SECONDS));
    }

    @Test
    void applicationShutdownFlipsReadinessBeforeDelayAndStopsClusterManagersAfterVerticleDrain(
            VertxTestContext testContext) throws Throwable {
        Vertx dedicatedVertx = Vertx.vertx();
        FakeRedisSupport.InMemoryRedis redis = new FakeRedisSupport.InMemoryRedis();
        AppConfig config = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("server", new JsonObject()
                                .put("readiness-drain-delay-ms", 120L)
                                .put("drain-timeout-ms", 1000L)
                                .put("shutdown-timeout-ms", 5000L))
                        .put("cluster", new JsonObject().put("enabled", false).put("node-name", "node-phased-shutdown"))
                        .put("redis", new JsonObject().put("enabled", false))
                        .put("kafka", new JsonObject().put("enabled", false)))));

        org.dynabot.health.HealthProbeService probeService =
                new org.dynabot.health.HealthProbeService(dedicatedVertx, config, 1000L, 60_000L);
        SessionManager sessionManager = SessionManager.create(dedicatedVertx, config);
        NodeHealthMonitor monitor = new NodeHealthMonitor(dedicatedVertx, config, sessionManager, redis.api());
        redis.api().set(List.of("dynamq:node:node-phased-shutdown", "99999"));
        redis.api().sadd(List.of("dynamq:nodes:active", "node-phased-shutdown"));

        List<String> order = new java.util.concurrent.CopyOnWriteArrayList<>();
        io.vertx.core.AbstractVerticle dummyMqttVerticle = new io.vertx.core.AbstractVerticle() {
            @Override
            public void stop(io.vertx.core.Promise<Void> stopPromise) {
                order.add("verticle-stop-start");
                // NodeHealthMonitor must still be registered while verticle is draining
                assertTrue(probeService.isDraining(), "HealthProbeService must already be draining before verticle stop");
                assertTrue(redis.strings.containsKey("dynamq:node:node-phased-shutdown"),
                        "NodeHealthMonitor must NOT unregister before verticle draining finishes");
                dedicatedVertx.setTimer(30L, id -> {
                    order.add("verticle-stop-complete");
                    stopPromise.complete();
                });
            }
        };

        String deploymentId = dedicatedVertx.deployVerticle(dummyMqttVerticle)
                .toCompletionStage()
                .toCompletableFuture()
                .get(5, TimeUnit.SECONDS);

        long startMs = System.currentTimeMillis();
        Future<Void> shutdownFuture = DynaMQApplication.shutdownAsync(
                dedicatedVertx,
                config.getReadinessDrainDelayMs(),
                probeService,
                null,
                monitor,
                sessionManager,
                null,
                null,
                null,
                List.of(deploymentId));

        // Immediately after shutdownAsync() is called, readiness must be draining
        assertTrue(probeService.isDraining(),
                "shutdownAsync() must immediately mark HealthProbeService as draining");
        assertTrue(order.isEmpty(),
                "Verticle must not be undeployed before readiness-drain-delay-ms elapses");

        shutdownFuture.onComplete(testContext.succeeding(v -> testContext.verify(() -> {
            long elapsedMs = System.currentTimeMillis() - startMs;
            assertTrue(elapsedMs >= 100L,
                    "shutdownAsync() must wait for readiness-drain-delay-ms before completing");
            assertEquals(List.of("verticle-stop-start", "verticle-stop-complete"), order);
            assertFalse(redis.strings.containsKey("dynamq:node:node-phased-shutdown"),
                    "NodeHealthMonitor must unregister after verticle draining completes");
            assertEquals(5000L, DynaMQApplication.resolveShutdownTimeoutMs(config));
            testContext.completeNow();
        })));

        assertTrue(testContext.awaitCompletion(5, TimeUnit.SECONDS));
    }
}
