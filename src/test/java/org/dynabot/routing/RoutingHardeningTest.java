package org.dynabot.routing;

import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.dynabot.config.AppConfig;
import org.dynabot.testutil.FakeRedisSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(VertxExtension.class)
class RoutingHardeningTest {

    private static DataRoute route(String id, String pattern, String kafkaTopic) {
        return DataRoute.builder()
                .id(id)
                .mqttTopicPattern(pattern)
                .kafkaTopic(kafkaTopic)
                .enabled(true)
                .transformType(DataRoute.TransformType.RAW)
                .build();
    }

    @Test
    void dataRouteQuotesRegexMetacharactersAndPreventsReDoS() {
        // Patterns with regex metacharacters must not throw PatternSyntaxException or act as regex
        DataRoute bracketRoute = route("r1", "sensors/[unclosed/temp", "kafka.t1");
        assertTrue(bracketRoute.matches("sensors/[unclosed/temp"));
        assertFalse(bracketRoute.matches("sensors/u/temp"));

        DataRoute dotStarRoute = route("r2", "sensors/.*/temp", "kafka.t2");
        assertTrue(dotStarRoute.matches("sensors/.*/temp"));
        assertFalse(dotStarRoute.matches("sensors/anything/temp"));

        DataRoute redosRoute = route("r3", "sensors/(a+)+$/temp", "kafka.t3");
        long startNanos = System.nanoTime();
        assertFalse(redosRoute.matches("sensors/" + "a".repeat(50) + "!/temp"));
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        assertTrue(elapsedMs < 100, "Literal pattern matching must not suffer ReDoS (took " + elapsedMs + "ms)");
        assertTrue(redosRoute.matches("sensors/(a+)+$/temp"));

        // Standard MQTT + and # wildcards must continue to work
        DataRoute plusRoute = route("r4", "devices/+/telemetry", "kafka.t4");
        assertTrue(plusRoute.matches("devices/dev1/telemetry"));
        assertFalse(plusRoute.matches("devices/dev1/sub/telemetry"));

        DataRoute hashRoute = route("r5", "devices/#", "kafka.t5");
        assertTrue(hashRoute.matches("devices/dev1"));
        assertTrue(hashRoute.matches("devices/dev1/telemetry/temp"));
        assertTrue(hashRoute.matches("devices"));
        assertFalse(hashRoute.matches("other/dev1"));

        DataRoute rootHash = route("r6", "#", "kafka.all");
        assertTrue(rootHash.matches("a/b/c"));
    }

    @Test
    void sameNodeRouteManagerReloadsOnSyncMessageAndAtomicallySwapsCache(Vertx vertx, VertxTestContext testContext)
            throws Throwable {
        FakeRedisSupport.InMemoryRedis redis = new FakeRedisSupport.InMemoryRedis();
        AppConfig config = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(new JsonObject()
                .put("cluster", new JsonObject().put("node-name", "node-1"))
                .put("redis", new JsonObject().put("enabled", true))));

        // Both instances share the EXACT same nodeId ("node-1"), simulating AdminApiVerticle and MqttBrokerVerticle
        RouteManager adminManager = new RouteManager(vertx, config, redis.api());
        RouteManager brokerManager = new RouteManager(vertx, config, redis.api());

        assertNotEquals(adminManager.getInstanceId(), brokerManager.getInstanceId(),
                "Each RouteManager instance must have a unique instanceId");

        // Pre-seed one route and load it into brokerManager
        DataRoute initialRoute = route("r-init", "init/+/topic", "kafka.init");
        adminManager.saveRoute(initialRoute)
                .compose(added -> brokerManager.loadRoutes())
                .compose(v -> {
                    testContext.verify(() -> {
                        assertEquals(1, brokerManager.getAllRoutes().size());
                        assertEquals(1, brokerManager.findAllMatchingRoutes("init/a/topic").size());
                    });

                    // Now adminManager adds a second route on the SAME nodeId
                    DataRoute secondRoute = route("r-2", "devices/+/temp", "kafka.temp");
                    return adminManager.saveRoute(secondRoute);
                })
                .onComplete(testContext.succeeding(addedSecond -> {
                    // Find the published sync payload from adminManager
                    String lastPublished = redis.publishedMessages.get(redis.publishedMessages.size() - 1);
                    String syncJson = lastPublished.substring(lastPublished.indexOf("::") + 2);

                    JsonObject parsed = new JsonObject(syncJson);
                    testContext.verify(() -> {
                        assertEquals("node-1", parsed.getString("sourceNode"));
                        assertEquals(adminManager.getInstanceId(), parsed.getString("sourceInstance"));
                    });

                    // Self-instance ignores its own message; brokerManager (same nodeId, different instanceId) reloads!
                    adminManager.handleSyncMessage(syncJson);
                    brokerManager.handleSyncMessage(syncJson);

                    // Give the async loadRoutes() a tick to complete
                    vertx.setTimer(150, id -> testContext.verify(() -> {
                        List<DataRoute> matched = brokerManager.findAllMatchingRoutes("devices/d1/temp");
                        assertEquals(1, matched.size(),
                                "Same-node broker RouteManager must reload routes after Admin API edit");
                        assertEquals("kafka.temp", matched.get(0).getKafkaTopic());
                        assertEquals(2, brokerManager.getAllRoutes().size());
                        testContext.completeNow();
                    }));
                }));

        assertTrue(testContext.awaitCompletion(5, TimeUnit.SECONDS));
    }
}
