package org.dynabot.session;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.redis.client.Redis;
import io.vertx.redis.client.RedisAPI;
import io.vertx.redis.client.RedisOptions;
import io.vertx.redis.client.Response;
import lombok.extern.slf4j.Slf4j;
import org.dynabot.config.AppConfig;
import org.dynabot.util.JsonUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Redis-backed bounded FIFO offline message queue per client.
 * Key format: dynamq:offline:<clientId>
 */
@Slf4j
public class RedisOfflineMessageStore implements OfflineMessageStore {

    public static final String OFFLINE_KEY_PREFIX = "dynamq:offline:";

    /**
     * Atomic bounded FIFO push: RPUSH + LTRIM (drops oldest on overflow) + EXPIRE.
     */
    static final String ENQUEUE_LUA_SCRIPT =
            "redis.call('RPUSH', KEYS[1], ARGV[1]) " +
            "local maxLen = tonumber(ARGV[2]) " +
            "if maxLen and maxLen > 0 then " +
            "    redis.call('LTRIM', KEYS[1], -maxLen, -1) " +
            "end " +
            "local ttl = tonumber(ARGV[3]) " +
            "if ttl and ttl > 0 then " +
            "    redis.call('EXPIRE', KEYS[1], ttl) " +
            "end " +
            "return redis.call('LLEN', KEYS[1])";

    /**
     * Atomic FIFO drain: LRANGE 0 -1 + DEL.
     */
    static final String DRAIN_LUA_SCRIPT =
            "local items = redis.call('LRANGE', KEYS[1], 0, -1) " +
            "redis.call('DEL', KEYS[1]) " +
            "return items";

    private final RedisAPI redis;
    private final ObjectMapper objectMapper;
    private final int maxQueueSize;
    private final int sessionExpirySeconds;

    public RedisOfflineMessageStore(Vertx vertx, AppConfig config) {
        this.objectMapper = JsonUtils.getMapper();
        this.maxQueueSize = config.getOfflineQueueMaxSize();
        this.sessionExpirySeconds = config.getSessionExpiry();

        RedisOptions options = new RedisOptions()
                .setConnectionString(config.getRedisConnectionString())
                .setMaxPoolSize(config.getRedisMaxPoolSize())
                .setMaxWaitingHandlers(config.getRedisMaxWaitingHandlers());

        Redis client = Redis.createClient(vertx, options);
        this.redis = RedisAPI.api(client);

        log.info("Redis offline message store initialized (maxQueueSize={}, ttl={}s)",
                maxQueueSize, sessionExpirySeconds);
    }

    /**
     * Package-private constructor for testing with an injected RedisAPI.
     */
    RedisOfflineMessageStore(AppConfig config, RedisAPI redis) {
        this.objectMapper = JsonUtils.getMapper();
        this.maxQueueSize = config.getOfflineQueueMaxSize();
        this.sessionExpirySeconds = config.getSessionExpiry();
        this.redis = redis;
    }

    @Override
    public Future<Void> enqueue(String clientId, OfflineMessage message) {
        if (clientId == null || message == null || maxQueueSize <= 0) {
            return Future.succeededFuture();
        }

        String key = OFFLINE_KEY_PREFIX + clientId;
        try {
            String json = objectMapper.writeValueAsString(message);
            return redis.eval(List.of(
                            ENQUEUE_LUA_SCRIPT,
                            "1",
                            key,
                            json,
                            String.valueOf(maxQueueSize),
                            String.valueOf(sessionExpirySeconds)))
                    .onSuccess(len -> log.debug("Enqueued offline message for {} (topic={}, qos={}, queueLen={})",
                            clientId, message.getTopic(), message.getQos(), len))
                    .onFailure(err -> log.error("Failed to enqueue offline message for {}: {}",
                            clientId, err.getMessage()))
                    .mapEmpty();
        } catch (Exception e) {
            log.error("Failed to serialize offline message for {}", clientId, e);
            return Future.failedFuture(e);
        }
    }

    @Override
    public Future<List<OfflineMessage>> drain(String clientId) {
        if (clientId == null) {
            return Future.succeededFuture(Collections.emptyList());
        }

        String key = OFFLINE_KEY_PREFIX + clientId;
        return redis.eval(List.of(DRAIN_LUA_SCRIPT, "1", key))
                .map(response -> {
                    if (response == null || response.size() == 0) {
                        return Collections.<OfflineMessage>emptyList();
                    }

                    List<OfflineMessage> messages = new ArrayList<>(response.size());
                    for (Response item : response) {
                        if (item != null) {
                            try {
                                OfflineMessage msg = objectMapper.readValue(item.toString(), OfflineMessage.class);
                                messages.add(msg);
                            } catch (Exception e) {
                                log.warn("Failed to deserialize offline message for {}: {}", clientId, e.getMessage());
                            }
                        }
                    }

                    log.debug("Drained {} offline messages for {}", messages.size(), clientId);
                    return messages;
                });
    }

    @Override
    public Future<Void> clear(String clientId) {
        if (clientId == null) {
            return Future.succeededFuture();
        }

        String key = OFFLINE_KEY_PREFIX + clientId;
        return redis.del(List.of(key))
                .onFailure(err -> log.warn("Failed to clear offline queue for {}: {}", clientId, err.getMessage()))
                .mapEmpty();
    }
}
