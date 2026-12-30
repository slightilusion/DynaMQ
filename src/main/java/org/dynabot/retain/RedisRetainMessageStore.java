package org.dynabot.retain;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.redis.client.*;
import lombok.extern.slf4j.Slf4j;
import org.dynabot.config.AppConfig;
import org.dynabot.session.ResilientRedisClient;
import org.dynabot.subscription.SubscriptionTree;
import org.dynabot.util.JsonUtils;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Redis-based implementation of RetainMessageStore.
 * Stores retained messages in Redis for cluster-wide access.
 * Uses Redis PubSub for cross-node cache invalidation.
 * Key format: dynamq:retain:{topic}
 */
@Slf4j
public class RedisRetainMessageStore implements RetainMessageStore {

    private static final String RETAIN_KEY_PREFIX = "dynamq:retain:";
    private static final String RETAIN_SYNC_CHANNEL = "dynamq:retain:sync";
    private static final int SCAN_COUNT = 200;
    private static final int MGET_BATCH_SIZE = 100;
    private static final int DEFAULT_LIST_LIMIT = 100;
    private static final int MAX_LIST_LIMIT = 500;
    private static final int MAX_SCAN_ITERATIONS = 10;

    private final Vertx vertx;
    private final ResilientRedisClient redisClient;
    private final RedisAPI directRedis;
    private final ObjectMapper objectMapper;
    private final String nodeId;
    private final long retainTtlSeconds;
    private volatile RedisConnection pubSubConnection;

    // Bounded LRU local cache for faster reads - high performance for million connections
    private final BoundedRetainCache localCache;

    public RedisRetainMessageStore(Vertx vertx, AppConfig config) {
        this.vertx = vertx;
        this.objectMapper = JsonUtils.getMapper();
        this.nodeId = config.getNodeName();
        this.retainTtlSeconds = config.getRetainTtlSeconds();
        this.localCache = new BoundedRetainCache(
                config.getRetainMaxEntries(),
                config.getRetainMaxPayloadBytes(),
                config.getRetainTtlSeconds());
        this.redisClient = ResilientRedisClient.getShared(vertx, config);
        this.directRedis = null;

        // Subscribe to cache invalidation notifications
        subscribeToCacheSync();

        log.info("Redis retain message store initialized with shared client, bounded cache (maxEntries={}, maxBytes={}, ttl={}s), and cluster sync",
                config.getRetainMaxEntries(), config.getRetainMaxPayloadBytes(), retainTtlSeconds);
    }

    /**
     * Package-private constructor for unit testing with an injected RedisAPI.
     */
    RedisRetainMessageStore(Vertx vertx, RedisAPI directRedis, String nodeId) {
        this.vertx = vertx;
        this.redisClient = null;
        this.directRedis = directRedis;
        this.objectMapper = new ObjectMapper();
        this.nodeId = nodeId;
        this.retainTtlSeconds = 0L;
        this.localCache = new BoundedRetainCache(
                BoundedRetainCache.DEFAULT_MAX_ENTRIES,
                BoundedRetainCache.DEFAULT_MAX_PAYLOAD_BYTES,
                0L);
    }

    private RedisAPI redis() {
        return directRedis != null ? directRedis : (redisClient != null ? redisClient.api() : null);
    }

    /**
     * Constructor for testing or direct RedisAPI injection.
     */
    public RedisRetainMessageStore(Vertx vertx, AppConfig config, RedisAPI redis) {
        this.vertx = vertx;
        this.objectMapper = JsonUtils.getMapper();
        this.nodeId = config.getNodeName();
        this.retainTtlSeconds = config.getRetainTtlSeconds();
        this.localCache = new BoundedRetainCache(
                config.getRetainMaxEntries(),
                config.getRetainMaxPayloadBytes(),
                config.getRetainTtlSeconds());
        this.redisClient = null;
        this.directRedis = redis;
    }

    int getLocalCacheSize() {
        return localCache.size();
    }

    long getLocalCachePayloadBytes() {
        return localCache.getCurrentPayloadBytes();
    }

    /**
     * Evict a topic from the local cache (useful for cache invalidation and testing).
     */
    void evictLocalCache(String topic) {
        localCache.remove(topic);
    }

    /**
     * Subscribe to cache sync notifications from other nodes
     */
    private void subscribeToCacheSync() {
        if (redisClient == null) {
            return;
        }

        redisClient.createPubSubConnection()
                .onSuccess(conn -> {
                    this.pubSubConnection = conn;
                    conn.handler(message -> {
                        if (message != null && message.size() >= 3) {
                            String type = message.get(0).toString();
                            if ("message".equals(type)) {
                                handleSyncMessage(message.get(2).toString());
                            }
                        }
                    });

                    RedisAPI.api(conn).subscribe(List.of(RETAIN_SYNC_CHANNEL))
                            .onSuccess(v -> log.info("Subscribed to retain message sync channel"))
                            .onFailure(err -> log.error("Failed to subscribe to retain sync", err));
                })
                .onFailure(err -> log.error("Failed to connect for retain sync", err));
    }

    /**
     * Handle cache sync message - invalidate local cache
     */
    private void handleSyncMessage(String payload) {
        try {
            io.vertx.core.json.JsonObject msg = new io.vertx.core.json.JsonObject(payload);
            String sourceNode = msg.getString("sourceNode");

            // Ignore messages from self
            if (nodeId.equals(sourceNode)) {
                return;
            }

            String action = msg.getString("action");
            String topic = msg.getString("topic");

            log.debug("Received retain sync: action={}, topic={}, from={}", action, topic, sourceNode);

            // Invalidate local cache
            if ("remove".equals(action) || "store".equals(action)) {
                localCache.remove(topic);
            }
        } catch (Exception e) {
            log.warn("Failed to handle retain sync message: {}", e.getMessage());
        }
    }

    /**
     * Publish cache invalidation notification
     */
    private void publishCacheSync(String action, String topic) {
        RedisAPI api = redis();
        if (api == null) {
            return;
        }

        io.vertx.core.json.JsonObject msg = new io.vertx.core.json.JsonObject()
                .put("action", action)
                .put("topic", topic)
                .put("sourceNode", nodeId)
                .put("timestamp", System.currentTimeMillis());

        api.publish(RETAIN_SYNC_CHANNEL, msg.encode())
                .onFailure(err -> log.error("Failed to publish retain sync", err));
    }

    @Override
    public Future<Void> store(String topic, Buffer payload, int qos) {
        if (payload == null || payload.length() == 0) {
            return remove(topic);
        }

        RedisAPI api = redis();
        if (api == null) {
            return Future.failedFuture("Redis client not connected");
        }

        String key = RETAIN_KEY_PREFIX + topic;

        RetainedMessage message = RetainedMessage.builder()
                .topic(topic)
                .payload(payload.getBytes())
                .qos(qos)
                .timestamp(System.currentTimeMillis())
                .build();

        try {
            String json = objectMapper.writeValueAsString(message);
            Future<Response> writeFuture = retainTtlSeconds > 0
                    ? api.setex(key, String.valueOf(retainTtlSeconds), json)
                    : api.set(List.of(key, json));
            return writeFuture
                    .onSuccess(v -> {
                        localCache.put(topic, message);
                        // Notify other nodes to invalidate their cache
                        publishCacheSync("store", topic);
                        log.debug("Stored retain message in Redis for topic: {} (ttl={}s)", topic, retainTtlSeconds);
                    })
                    .onFailure(err -> log.error("Failed to store retain message: {}", err.getMessage()))
                    .mapEmpty();
        } catch (Exception e) {
            log.error("Failed to serialize retain message", e);
            return Future.failedFuture(e);
        }
    }

    @Override
    public Future<Optional<RetainedMessage>> get(String topic) {
        // Check local cache first for high performance
        RetainedMessage cached = localCache.get(topic);
        if (cached != null) {
            return Future.succeededFuture(Optional.of(cached));
        }

        RedisAPI api = redis();
        if (api == null) {
            return Future.failedFuture("Redis client not connected");
        }

        String key = RETAIN_KEY_PREFIX + topic;
        return api.get(key)
                .map(response -> {
                    if (response != null) {
                        try {
                            RetainedMessage message = objectMapper.readValue(
                                    response.toString(), RetainedMessage.class);
                            localCache.put(topic, message);
                            return Optional.of(message);
                        } catch (Exception e) {
                            log.warn("Failed to deserialize retain message: {}", e.getMessage());
                            return Optional.<RetainedMessage>empty();
                        }
                    }
                    return Optional.<RetainedMessage>empty();
                });
    }

    @Override
    public Future<Void> remove(String topic) {
        String key = RETAIN_KEY_PREFIX + topic;
        localCache.remove(topic);

        RedisAPI api = redis();
        if (api == null) {
            return Future.failedFuture("Redis client not connected");
        }

        return api.del(List.of(key))
                .onSuccess(v -> {
                    // Notify other nodes to invalidate their cache
                    publishCacheSync("remove", topic);
                    log.debug("Removed retain message from Redis for topic: {}", topic);
                })
                .onFailure(err -> log.error("Failed to remove retain message: {}", err.getMessage()))
                .mapEmpty();
    }

    @Override
    public Future<List<RetainedMessage>> getMatching(String topicFilter) {
        RedisAPI api = redis();
        if (api == null) {
            return Future.failedFuture("Redis client not connected");
        }

        Set<String> matchingKeys = new LinkedHashSet<>();
        return scanMatchingKeys(api, "0", topicFilter, matchingKeys)
                .compose(keys -> {
                    if (keys.isEmpty()) {
                        return Future.succeededFuture(new ArrayList<RetainedMessage>());
                    }
                    return fetchBatchedMessages(api, new ArrayList<>(keys), 0, topicFilter, new ArrayList<>());
                });
    }

    private Future<Set<String>> scanMatchingKeys(RedisAPI api, String cursor, String topicFilter,
            Set<String> matchingKeys) {
        return api.scan(List.of(cursor, "MATCH", RETAIN_KEY_PREFIX + "*", "COUNT", String.valueOf(SCAN_COUNT)))
                .compose(scanResponse -> {
                    if (scanResponse == null || scanResponse.size() < 2) {
                        return Future.succeededFuture(matchingKeys);
                    }

                    String nextCursor = scanResponse.get(0).toString();
                    Response keysBatch = scanResponse.get(1);
                    if (keysBatch != null) {
                        for (Response keyResp : keysBatch) {
                            String key = keyResp.toString();
                            if (key.startsWith(RETAIN_KEY_PREFIX)) {
                                String topic = key.substring(RETAIN_KEY_PREFIX.length());
                                if (SubscriptionTree.topicMatches(topicFilter, topic)) {
                                    matchingKeys.add(key);
                                }
                            }
                        }
                    }

                    if ("0".equals(nextCursor)) {
                        return Future.succeededFuture(matchingKeys);
                    }
                    return scanMatchingKeys(api, nextCursor, topicFilter, matchingKeys);
                });
    }

    private Future<List<RetainedMessage>> fetchBatchedMessages(RedisAPI api, List<String> keys, int offset,
            String topicFilter, List<RetainedMessage> result) {
        if (offset >= keys.size()) {
            log.debug("Found {} retain messages matching filter: {}", result.size(), topicFilter);
            return Future.succeededFuture(result);
        }

        int end = Math.min(offset + MGET_BATCH_SIZE, keys.size());
        List<String> batch = keys.subList(offset, end);

        return api.mget(batch)
                .compose(response -> {
                    if (response != null) {
                        for (int i = 0; i < response.size(); i++) {
                            Response value = response.get(i);
                            if (value != null) {
                                try {
                                    RetainedMessage message = objectMapper.readValue(
                                            value.toString(), RetainedMessage.class);
                                    if (SubscriptionTree.topicMatches(topicFilter, message.getTopic())) {
                                        result.add(message);
                                    }
                                } catch (Exception e) {
                                    log.warn("Failed to deserialize retain message", e);
                                }
                            }
                        }
                    }
                    return fetchBatchedMessages(api, keys, end, topicFilter, result);
                });
    }

    @Override
    public Future<RetainedMessagePage> list(String prefix, String cursor, int limit) {
        RedisAPI api = redis();
        if (api == null) {
            return Future.failedFuture("Redis client not connected");
        }

        String normalizedPrefix = prefix != null ? prefix : "";
        String startCursor = (cursor == null || cursor.isBlank()) ? "0" : cursor.trim();
        int cappedLimit = Math.max(1, Math.min(limit <= 0 ? DEFAULT_LIST_LIMIT : limit, MAX_LIST_LIMIT));
        String pattern = RETAIN_KEY_PREFIX + escapeRedisGlob(normalizedPrefix) + "*";

        return scanRetainKeys(api, pattern, normalizedPrefix, startCursor, cappedLimit, 0, new LinkedHashSet<>())
                .compose(scanResult -> {
                    boolean hasMore = !"0".equals(scanResult.nextCursor);
                    if (scanResult.keys.isEmpty()) {
                        return Future.succeededFuture(new RetainedMessagePage(List.of(), scanResult.nextCursor, hasMore));
                    }
                    return api.mget(scanResult.keys)
                            .map(mgetResp -> {
                                List<RetainedMessage> messages = new ArrayList<>();
                                if (mgetResp != null) {
                                    for (int i = 0; i < mgetResp.size(); i++) {
                                        Response value = mgetResp.get(i);
                                        if (value == null) {
                                            continue;
                                        }
                                        try {
                                            RetainedMessage message = objectMapper.readValue(
                                                    value.toString(), RetainedMessage.class);
                                            if (message.getTopic() != null
                                                    && (normalizedPrefix.isEmpty()
                                                            || message.getTopic().startsWith(normalizedPrefix))) {
                                                messages.add(message);
                                            }
                                        } catch (Exception e) {
                                            log.warn("Failed to deserialize retain message during list: {}", e.getMessage());
                                        }
                                    }
                                }
                                return new RetainedMessagePage(messages, scanResult.nextCursor, hasMore);
                            });
                });
    }

    private record RetainScanResult(List<String> keys, String nextCursor) {
    }

    private Future<RetainScanResult> scanRetainKeys(RedisAPI api, String pattern, String prefix,
            String cursor, int limit, int iteration, Set<String> collected) {
        int remaining = Math.max(1, limit - collected.size());
        return api.scan(List.of(cursor, "MATCH", pattern, "COUNT", String.valueOf(remaining)))
                .compose(scanResponse -> {
                    if (scanResponse == null || scanResponse.size() < 2) {
                        return Future.succeededFuture(new RetainScanResult(new ArrayList<>(collected), "0"));
                    }

                    String nextCursor = scanResponse.get(0).toString();
                    Response batch = scanResponse.get(1);
                    if (batch != null) {
                        for (Response keyResp : batch) {
                            String key = keyResp.toString();
                            if (key.startsWith(RETAIN_KEY_PREFIX)) {
                                String topic = key.substring(RETAIN_KEY_PREFIX.length());
                                if (prefix.isEmpty() || topic.startsWith(prefix)) {
                                    collected.add(key);
                                    if (collected.size() >= limit) {
                                        break;
                                    }
                                }
                            }
                        }
                    }

                    if ("0".equals(nextCursor) || collected.size() >= limit || iteration + 1 >= MAX_SCAN_ITERATIONS) {
                        return Future.succeededFuture(new RetainScanResult(new ArrayList<>(collected), nextCursor));
                    }
                    return scanRetainKeys(api, pattern, prefix, nextCursor, limit, iteration + 1, collected);
                });
    }

    private static String escapeRedisGlob(String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(input.length());
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (c == '*' || c == '?' || c == '[' || c == ']' || c == '\\') {
                sb.append('\\');
            }
            sb.append(c);
        }
        return sb.toString();
    }

    /**
     * Close the dedicated Pub/Sub connection for cache invalidation.
     */
    public void stop() {
        RedisConnection conn = pubSubConnection;
        pubSubConnection = null;
        if (conn != null) {
            try {
                conn.close();
            } catch (Exception e) {
                log.debug("Error closing retain sync connection: {}", e.getMessage());
            }
        }
    }
}
