package org.dynabot.acl;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.redis.client.RedisAPI;
import io.vertx.redis.client.RedisConnection;
import io.vertx.redis.client.Response;
import lombok.extern.slf4j.Slf4j;
import org.dynabot.config.AppConfig;
import org.dynabot.session.ResilientRedisClient;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Redis-backed ACL provider for distributed deployments.
 * Stores ACL rules in Redis and supports dynamic updates with atomic immutable rule snapshots.
 */
@Slf4j
public class RedisAclProvider implements AclProvider {

    static final String ACL_RULES_KEY = "dynamq:acl:rules";
    public static final String ACL_RULES_HASH_KEY = "dynamq:acl:rules:hash";
    public static final String ACL_SYNC_CHANNEL = "dynamq:acl:sync";
    private static final long REFRESH_INTERVAL_MS = 30000; // 30 seconds

    private final Vertx vertx;
    private final ResilientRedisClient redisClient;
    private final RedisAPI directRedis;
    private final ObjectMapper objectMapper;
    private final AtomicReference<List<AclRule>> rulesRef = new AtomicReference<>(List.of());
    private final boolean defaultAllow;

    private Long refreshTimerId;
    private volatile RedisConnection pubSubConnection;
    private volatile ResilientRedisClient.PubSubRegistration pubSubRegistration;

    public RedisAclProvider(Vertx vertx, AppConfig config) {
        this(vertx, ResilientRedisClient.getShared(vertx, config), null, config, true);
    }

    public RedisAclProvider(Vertx vertx, RedisAPI redis, AppConfig config, boolean startPeriodicRefresh) {
        this(vertx, null, redis, config, startPeriodicRefresh);
    }

    private RedisAclProvider(Vertx vertx, ResilientRedisClient redisClient, RedisAPI directRedis,
            AppConfig config, boolean startPeriodicRefresh) {
        this.vertx = vertx;
        this.redisClient = redisClient;
        this.directRedis = directRedis;
        this.defaultAllow = config.isAclDefaultAllow();
        this.objectMapper = new ObjectMapper();

        if (startPeriodicRefresh) {
            // Initial load
            reload().onComplete(ar -> {
                if (ar.succeeded()) {
                    log.info("RedisAclProvider initialized with {} rules", rulesRef.get().size());
                } else {
                    log.error("Failed to initialize RedisAclProvider", ar.cause());
                }
            });

            // Schedule periodic refresh as safety fallback
            refreshTimerId = vertx.setPeriodic(REFRESH_INTERVAL_MS, id -> reload());

            // Subscribe to real-time ACL invalidation events
            subscribeToAclSync();
        }
    }

    /**
     * Subscribe to ACL sync channel for immediate cross-node cache invalidation.
     */
    private void subscribeToAclSync() {
        if (redisClient == null) {
            return;
        }

        this.pubSubRegistration = redisClient.subscribe(
                ACL_SYNC_CHANNEL,
                (channel, payload) -> handleAclSyncMessage(payload),
                () -> {
                    log.info("ACL sync Pub/Sub reconnected; reloading ACL rules");
                    reload().onFailure(err -> log.warn("Failed to reload ACL rules after Pub/Sub reconnect: {}",
                            err.getMessage()));
                });
    }

    /**
     * Attach a Redis PubSub connection to the ACL sync channel (package-private for testing).
     */
    void attachPubSubConnection(RedisConnection conn) {
        if (conn == null) {
            return;
        }
        this.pubSubConnection = conn;
        conn.handler(message -> {
            if (message != null && message.size() >= 3) {
                String type = message.get(0).toString();
                if ("message".equals(type)) {
                    String channel = message.get(1).toString();
                    if (ACL_SYNC_CHANNEL.equals(channel)) {
                        handleAclSyncMessage(message.get(2).toString());
                    }
                }
            }
        });

        RedisAPI.api(conn).subscribe(List.of(ACL_SYNC_CHANNEL))
                .onSuccess(v -> log.info("Subscribed to ACL sync channel: {}", ACL_SYNC_CHANNEL))
                .onFailure(err -> log.error("Failed to subscribe to ACL sync channel: {}", ACL_SYNC_CHANNEL, err));
    }

    /**
     * Handle an ACL invalidation notification by triggering an immediate reload.
     */
    void handleAclSyncMessage(String payload) {
        log.debug("Received ACL sync notification: {}", payload);
        reload().onFailure(err -> log.warn("Failed to reload ACL rules after sync event: {}", err.getMessage()));
    }

    private RedisAPI getRedis() {
        return directRedis != null ? directRedis : (redisClient != null ? redisClient.api() : null);
    }

    @Override
    public Future<Boolean> checkPermission(String clientId, String username, String action, String topic) {
        List<AclRule> snapshot = rulesRef.get();
        for (AclRule rule : snapshot) {
            if (rule.matches(clientId, username, action, topic)) {
                log.debug("ACL matched rule {}: client={}, action={}, topic={}, allow={}",
                        rule.getId(), clientId, action, topic, rule.isAllow());
                return Future.succeededFuture(rule.isAllow());
            }
        }

        log.debug("ACL no matching rule: client={}, action={}, topic={}, defaultAllow={}",
                clientId, action, topic, defaultAllow);
        return Future.succeededFuture(defaultAllow);
    }

    @Override
    public Future<Void> reload() {
        RedisAPI redis = getRedis();
        if (redis == null) {
            return Future.succeededFuture();
        }
        return redis.hgetall(ACL_RULES_HASH_KEY)
                .compose(hashResponse -> {
                    if (hashResponse != null && hashResponse.size() > 0) {
                        List<AclRule> loadedRules = parseRulesFromHash(hashResponse);
                        loadedRules.sort(Comparator.comparingInt(AclRule::getPriority).reversed());
                        List<AclRule> snapshot = List.copyOf(loadedRules);
                        rulesRef.set(snapshot);
                        log.debug("Reloaded {} ACL rules from Redis hash", snapshot.size());
                        return Future.succeededFuture((Void) null);
                    }
                    // Fallback to legacy JSON array key for backward compatibility
                    return redis.get(ACL_RULES_KEY)
                            .map(response -> {
                                if (response != null) {
                                    try {
                                        List<AclRule> loadedRules = objectMapper.readValue(
                                                response.toString(),
                                                new TypeReference<List<AclRule>>() {
                                                });
                                        loadedRules.sort(Comparator.comparingInt(AclRule::getPriority).reversed());
                                        List<AclRule> snapshot = List.copyOf(loadedRules);
                                        rulesRef.set(snapshot);
                                        log.debug("Reloaded {} ACL rules from legacy Redis key", snapshot.size());
                                    } catch (Exception e) {
                                        log.error("Failed to parse ACL rules from Redis", e);
                                    }
                                } else if (hashResponse != null) {
                                    // Hash exists (empty) and no legacy key: clear cached rules
                                    rulesRef.set(List.of());
                                }
                                return (Void) null;
                            });
                })
                .recover(err -> {
                    log.error("Failed to load ACL rules from Redis", err);
                    return Future.succeededFuture();
                });
    }

    private List<AclRule> parseRulesFromHash(Response hashResponse) {
        List<AclRule> loadedRules = new ArrayList<>();
        for (String key : hashResponse.getKeys()) {
            Response value = hashResponse.get(key);
            if (value == null) {
                continue;
            }
            try {
                AclRule rule = objectMapper.readValue(value.toString(), AclRule.class);
                if (rule.getId() == null || rule.getId().isBlank()) {
                    rule.setId(key);
                }
                loadedRules.add(rule);
            } catch (Exception e) {
                log.warn("Failed to parse ACL rule {}: {}", key, e.getMessage());
            }
        }
        return loadedRules;
    }

    @Override
    public Future<Void> addRule(AclRule rule) {
        if (rule.getId() == null || rule.getId().isEmpty()) {
            rule.setId(UUID.randomUUID().toString());
        }

        RedisAPI redis = getRedis();
        if (redis == null) {
            return Future.failedFuture("Redis client not connected");
        }

        try {
            String json = objectMapper.writeValueAsString(rule);
            return redis.hset(List.of(ACL_RULES_HASH_KEY, rule.getId(), json))
                    .compose(v -> {
                        rulesRef.updateAndGet(current -> {
                            List<AclRule> updated = new ArrayList<>(current);
                            updated.removeIf(r -> rule.getId().equals(r.getId()));
                            updated.add(rule);
                            updated.sort(Comparator.comparingInt(AclRule::getPriority).reversed());
                            return List.copyOf(updated);
                        });
                        return publishAclSync(redis, "add", rule.getId());
                    })
                    .onSuccess(v -> log.info("Added ACL rule: {}", rule.getId()))
                    .onFailure(err -> log.error("Failed to save ACL rule", err));
        } catch (Exception e) {
            return Future.failedFuture(e);
        }
    }

    @Override
    public Future<Void> removeRule(String ruleId) {
        RedisAPI redis = getRedis();
        if (redis == null) {
            return Future.failedFuture("Redis client not connected");
        }

        return redis.hdel(List.of(ACL_RULES_HASH_KEY, ruleId))
                .compose(v -> {
                    rulesRef.updateAndGet(current -> current.stream()
                            .filter(r -> !ruleId.equals(r.getId()))
                            .toList());
                    return publishAclSync(redis, "delete", ruleId);
                })
                .onSuccess(v -> log.info("Removed ACL rule: {}", ruleId))
                .onFailure(err -> log.error("Failed to remove ACL rule", err));
    }

    private Future<Void> publishAclSync(RedisAPI redis, String action, String ruleId) {
        String payload = new io.vertx.core.json.JsonObject()
                .put("action", action)
                .put("ruleId", ruleId)
                .put("timestamp", System.currentTimeMillis())
                .encode();
        return redis.publish(ACL_SYNC_CHANNEL, payload)
                .recover(err -> {
                    log.warn("Failed to publish ACL sync event: {}", err.getMessage());
                    return Future.succeededFuture();
                })
                .mapEmpty();
    }

    public List<AclRule> getRulesSnapshot() {
        return rulesRef.get();
    }

    /**
     * Stop the periodic refresh and unregister Pub/Sub subscription.
     */
    public void stop() {
        if (refreshTimerId != null) {
            vertx.cancelTimer(refreshTimerId);
            refreshTimerId = null;
        }
        ResilientRedisClient.PubSubRegistration reg = this.pubSubRegistration;
        this.pubSubRegistration = null;
        if (reg != null) {
            try {
                reg.close();
            } catch (Exception e) {
                log.debug("Error closing ACL sync PubSub registration: {}", e.getMessage());
            }
        }
        RedisConnection conn = this.pubSubConnection;
        this.pubSubConnection = null;
        if (conn != null) {
            try {
                conn.close();
            } catch (Exception e) {
                log.debug("Error closing ACL sync PubSub connection: {}", e.getMessage());
            }
        }
    }
}
