package org.dynabot.session;

import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.dynabot.config.AppConfig;
import org.dynabot.testutil.InMemoryRedisAPI;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(VertxExtension.class)
class RedisOfflineMessageStoreTest {

    @Test
    void enqueueDrainFifoBoundedAndSetsSessionExpiryTtl(VertxTestContext ctx) {
        InMemoryRedisAPI redis = new InMemoryRedisAPI();
        AppConfig config = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("mqtt", new JsonObject()
                                .put("session-expiry", 3600)
                                .put("offline-queue-max-size", 3)))));

        RedisOfflineMessageStore store = new RedisOfflineMessageStore(config, redis.api());
        String clientId = "offline-client";

        store.enqueue(clientId, msg("t/1", "m1", 1))
                .compose(v -> store.enqueue(clientId, msg("t/2", "m2", 2)))
                .compose(v -> store.enqueue(clientId, msg("t/3", "m3", 1)))
                .compose(v -> store.enqueue(clientId, msg("t/4", "m4", 2))) // overflow: drops m1
                .compose(v -> {
                    String key = RedisOfflineMessageStore.OFFLINE_KEY_PREFIX + clientId;
                    ctx.verify(() -> {
                        assertTrue(redis.hasTtl(key), "Offline queue key must have sessionExpiry TTL");
                        assertEquals(3600, redis.getTtlSeconds(key));
                    });
                    return store.drain(clientId);
                })
                .compose(drained -> {
                    ctx.verify(() -> {
                        assertEquals(3, drained.size(), "Queue should be bounded to max size 3");
                        assertEquals("m2", drained.get(0).getPayloadAsBuffer().toString());
                        assertEquals(2, drained.get(0).getQos());
                        assertEquals("m3", drained.get(1).getPayloadAsBuffer().toString());
                        assertEquals(1, drained.get(1).getQos());
                        assertEquals("m4", drained.get(2).getPayloadAsBuffer().toString());
                        assertEquals(2, drained.get(2).getQos());
                    });
                    // Second drain must be empty (atomic LRANGE + DEL)
                    return store.drain(clientId);
                })
                .onComplete(ctx.succeeding(secondDrain -> {
                    ctx.verify(() -> assertTrue(secondDrain.isEmpty()));
                    ctx.completeNow();
                }));
    }

    @Test
    void localOfflineStoreBoundedFifo(VertxTestContext ctx) {
        LocalOfflineMessageStore store = new LocalOfflineMessageStore(2);
        store.enqueue("c1", msg("t/1", "first", 1))
                .compose(v -> store.enqueue("c1", msg("t/2", "second", 1)))
                .compose(v -> store.enqueue("c1", msg("t/3", "third", 2)))
                .compose(v -> store.drain("c1"))
                .onComplete(ctx.succeeding(drained -> {
                    ctx.verify(() -> {
                        assertEquals(2, drained.size());
                        assertEquals("second", drained.get(0).getPayloadAsBuffer().toString());
                        assertEquals("third", drained.get(1).getPayloadAsBuffer().toString());
                    });
                    ctx.completeNow();
                }));
    }

    private static OfflineMessage msg(String topic, String payload, int qos) {
        return OfflineMessage.builder()
                .topic(topic)
                .payload(payload.getBytes(StandardCharsets.UTF_8))
                .qos(qos)
                .retain(false)
                .timestamp(System.currentTimeMillis())
                .build();
    }
}
