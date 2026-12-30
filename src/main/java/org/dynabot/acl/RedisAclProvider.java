package org.dynabot.acl;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.redis.client.RedisAPI;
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

    private static final String ACL_RULES_KEY = "dynamq:acl:rules";
    private static final long REFRESH_INTERVAL_MS = 30000; // 30 seconds

    private final Vertx vertx;
    private final ResilientRedisClient redisClient;
    private final RedisAPI directRedis;
    private final ObjectMapper objectMapper;
    private final AtomicReference<List<AclRule>> rulesRef = new AtomicReference<>(List.of());
    private final boolean defaultAllow;

    private Long refreshTimerId;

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

            // Schedule periodic refresh
            refreshTimerId = vertx.setPeriodic(REFRESH_INTERVAL_MS, id -> reload());
        }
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
                            log.debug("Reloaded {} ACL rules from Redis", snapshot.size());
                        } catch (Exception e) {
                            log.error("Failed to parse ACL rules from Redis", e);
                        }
                    }
                    return (Void) null;
                })
                .recover(err -> {
                    log.error("Failed to load ACL rules from Redis", err);
                    return Future.succeededFuture();
                });
    }

    @Override
    public Future<Void> addRule(AclRule rule) {
        if (rule.getId() == null || rule.getId().isEmpty()) {
            rule.setId(UUID.randomUUID().toString());
        }

        List<AclRule> updatedSnapshot = rulesRef.updateAndGet(current -> {
            List<AclRule> updated = new ArrayList<>(current);
            updated.add(rule);
            updated.sort(Comparator.comparingInt(AclRule::getPriority).reversed());
            return List.copyOf(updated);
        });

        return saveRules(updatedSnapshot)
                .onSuccess(v -> log.info("Added ACL rule: {}", rule.getId()))
                .onFailure(err -> log.error("Failed to save ACL rule", err));
    }

    @Override
    public Future<Void> removeRule(String ruleId) {
        List<AclRule> updatedSnapshot = rulesRef.updateAndGet(current -> current.stream()
                .filter(r -> !r.getId().equals(ruleId))
                .toList());

        return saveRules(updatedSnapshot)
                .onSuccess(v -> log.info("Removed ACL rule: {}", ruleId))
                .onFailure(err -> log.error("Failed to save ACL rules after removal", err));
    }

    private Future<Void> saveRules(List<AclRule> snapshot) {
        RedisAPI redis = getRedis();
        if (redis == null) {
            return Future.failedFuture("Redis client not connected");
        }
        try {
            String json = objectMapper.writeValueAsString(snapshot);
            return redis.set(List.of(ACL_RULES_KEY, json)).mapEmpty();
        } catch (Exception e) {
            return Future.failedFuture(e);
        }
    }

    public List<AclRule> getRulesSnapshot() {
        return rulesRef.get();
    }

    /**
     * Stop the periodic refresh
     */
    public void stop() {
        if (refreshTimerId != null) {
            vertx.cancelTimer(refreshTimerId);
            refreshTimerId = null;
        }
    }
}
