package org.dynabot.retain;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.dynabot.config.AppConfig;
import org.dynabot.testutil.FakeRedisSupport;
import org.dynabot.testutil.InMemoryRedisAPI;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.List;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(VertxExtension.class)
class RedisRetainMessageStoreTest {

    @Test
    void deserializesAfterLocalCacheEvictionInGetAndGetMatching(Vertx vertx, VertxTestContext ctx) {
        InMemoryRedisAPI redis = new InMemoryRedisAPI();
        AppConfig config = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("cluster", new JsonObject().put("node-name", "node-1"))
                        .put("redis", new JsonObject().put("enabled", true)))));

        RedisRetainMessageStore store = new RedisRetainMessageStore(vertx, config, redis.api());

        store.store("sensors/room1/temp", Buffer.buffer("22.5"), 1)
                .compose(v -> store.store("sensors/room2/temp", Buffer.buffer("24.0"), 2))
                .compose(v -> {
                    // Evict local cache to force Redis deserialization
                    store.evictLocalCache("sensors/room1/temp");
                    store.evictLocalCache("sensors/room2/temp");
                    return store.get("sensors/room1/temp");
                })
                .compose(opt -> {
                    ctx.verify(() -> {
                        assertTrue(opt.isPresent(), "Retained message should deserialize from Redis after cache eviction");
                        assertEquals("sensors/room1/temp", opt.get().getTopic());
                        assertEquals("22.5", opt.get().getPayloadAsBuffer().toString());
                        assertEquals(1, opt.get().getQos());
                    });
                    return store.getMatching("sensors/+/temp");
                })
                .onComplete(ctx.succeeding(matches -> {
                    ctx.verify(() -> {
                        assertEquals(2, matches.size(), "Wildcard getMatching should deserialize all matching retained messages");
                    });
                    ctx.completeNow();
                }));
    }

    @Test
    void getMatchingUsesScanAndBatchedMgetWithoutKeys(Vertx vertx, VertxTestContext testContext) throws Throwable {
        FakeRedisSupport.InMemoryRedis redis = new FakeRedisSupport.InMemoryRedis();
        redis.scanPageSize = 2; // Force multiple SCAN pages

        RedisRetainMessageStore store = new RedisRetainMessageStore(vertx, redis.api(), "node-1");

        Future.all(
                store.store("sensors/room1/temp", Buffer.buffer("22.5"), 1),
                store.store("sensors/room2/temp", Buffer.buffer("23.1"), 0),
                store.store("sensors/room1/humidity", Buffer.buffer("55"), 1),
                store.store("alerts/fire", Buffer.buffer("alarm"), 1),
                store.store("sensors/room3/temp", Buffer.buffer("19.8"), 1)
        ).compose(v -> store.getMatching("sensors/+/temp"))
                .onComplete(testContext.succeeding(messages -> testContext.verify(() -> {
                    assertEquals(3, messages.size(), "Should match all 3 sensors/+/temp retained messages");
                    assertTrue(redis.scanCallCount.get() >= 2, "Should iterate multiple SCAN pages");
                    assertTrue(redis.mgetCallCount.get() >= 1, "Should fetch matched retained messages via MGET");
                    assertFalse(redis.commandsExecuted.contains("keys"), "Must never call Redis KEYS");

                    List<String> topics = messages.stream().map(RetainedMessage::getTopic).toList();
                    assertTrue(topics.contains("sensors/room1/temp"));
                    assertTrue(topics.contains("sensors/room2/temp"));
                    assertTrue(topics.contains("sensors/room3/temp"));
                    testContext.completeNow();
                })));

        assertTrue(testContext.awaitCompletion(5, TimeUnit.SECONDS));
    }
}
