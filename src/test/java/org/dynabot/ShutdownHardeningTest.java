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
}
