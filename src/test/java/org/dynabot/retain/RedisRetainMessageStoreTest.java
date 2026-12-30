package org.dynabot.retain;

import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.dynabot.config.AppConfig;
import org.dynabot.testutil.InMemoryRedisAPI;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(VertxExtension.class)
class RedisRetainMessageStoreTest {

    @Test
    void deserializesAfterLocalCacheEvictionInGetAndGetMatching(Vertx vertx, VertxTestContext ctx) {
        InMemoryRedisAPI redis = new InMemoryRedisAPI();
        AppConfig config = new AppConfig(new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("cluster", new JsonObject().put("node-name", "node-1"))
                        .put("redis", new JsonObject().put("enabled", true))));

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
}
