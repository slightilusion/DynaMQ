package org.dynabot.session;

import io.vertx.core.Vertx;
import io.vertx.redis.client.RedisAPI;
import org.dynabot.config.AppConfig;

/**
 * Test helper to instantiate Redis-backed session/offline managers with an injected RedisAPI.
 */
public final class TestSessionFactory {

    private TestSessionFactory() {
    }

    public static RedisSessionManager createRedisSessionManager(Vertx vertx, AppConfig config, RedisAPI redis) {
        return new RedisSessionManager(vertx, config, redis);
    }

    public static RedisOfflineMessageStore createRedisOfflineMessageStore(AppConfig config, RedisAPI redis) {
        return new RedisOfflineMessageStore(config, redis);
    }
}
