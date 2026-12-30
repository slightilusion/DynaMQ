package org.dynabot.subscription;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.redis.client.RedisAPI;
import io.vertx.redis.client.Response;
import lombok.extern.slf4j.Slf4j;
import org.dynabot.config.AppConfig;
import org.dynabot.session.ResilientRedisClient;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Manages MQTT subscriptions with topic filter matching.
 * Supports + (single level) and # (multi level) wildcards.
 * Persists subscriptions to Redis for Admin API access.
 */
@Slf4j
public class SubscriptionManager {

    private static final String SUBSCRIPTION_KEY_PREFIX = "dynamq:subscriptions:";

    private final Vertx vertx;
    private final SubscriptionTree subscriptionTree;
    private final ConcurrentHashMap<String, SubscriptionTree> sharedGroupTrees = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicInteger> sharedGroupCounters = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Map<String, Integer>> clientSubscriptions = new ConcurrentHashMap<>();
    // In-memory fallback for persisted subscriptions of offline clients when Redis is disabled
    private final ConcurrentHashMap<String, Map<String, Integer>> persistedLocalSubscriptions = new ConcurrentHashMap<>();
    private volatile int maxSubscriptionsPerClient;
    private RedisAPI redis;
    private ResilientRedisClient redisClient;
    private ObjectMapper objectMapper = org.dynabot.util.JsonUtils.getMapper();

    public static SubscriptionManager create(Vertx vertx) {
        return new SubscriptionManager(vertx, 0);
    }

    public static SubscriptionManager create(Vertx vertx, AppConfig config) {
        int cap = config != null ? config.getMaxSubscriptionsPerClient() : 0;
        return new SubscriptionManager(vertx, cap);
    }

    private SubscriptionManager(Vertx vertx, int maxSubscriptionsPerClient) {
        this.vertx = vertx;
        this.subscriptionTree = new SubscriptionTree();
        this.maxSubscriptionsPerClient = Math.max(0, maxSubscriptionsPerClient);
    }

    public void setMaxSubscriptionsPerClient(int maxSubscriptionsPerClient) {
        this.maxSubscriptionsPerClient = Math.max(0, maxSubscriptionsPerClient);
    }

    public int getMaxSubscriptionsPerClient() {
        return maxSubscriptionsPerClient;
    }

    /**
     * Set Redis client for persistence (optional, if not set subscriptions are
     * local only)
     */
    public void setRedis(RedisAPI redis) {
        this.redis = redis;
        log.info("SubscriptionManager Redis persistence enabled");
    }

    /**
     * Set shared ResilientRedisClient for persistence
     */
    public void setRedisClient(ResilientRedisClient redisClient) {
        this.redisClient = redisClient;
        log.info("SubscriptionManager shared ResilientRedisClient persistence enabled");
    }

    private RedisAPI resolveRedis() {
        if (redis != null) {
            return redis;
        }
        return redisClient != null ? redisClient.api() : null;
    }

    /**
     * Add a subscription for a client (enforces configured per-client cap if set).
     */
    public void addSubscription(String clientId, String topicFilter, int qos) {
        if (!tryAddSubscription(clientId, topicFilter, qos)) {
            log.warn("Rejected subscription for client {} on {}: maxSubscriptionsPerClient ({}) reached",
                    clientId, topicFilter, maxSubscriptionsPerClient);
        }
    }

    /**
     * Attempt to add a subscription for a client, enforcing {@code maxSubscriptionsPerClient}
     * if configured (&gt; 0). Re-subscribing to an existing filter updates its QoS and succeeds.
     *
     * @return true if the subscription was added or updated; false if rejected due to cap or invalid shared filter
     */
    public boolean tryAddSubscription(String clientId, String topicFilter, int qos) {
        if (clientId == null || topicFilter == null || topicFilter.isEmpty()) {
            return false;
        }
        Optional<SharedSubscription> shared = Optional.empty();
        if (SharedSubscription.isSharedFilter(topicFilter)) {
            shared = SharedSubscription.parse(topicFilter);
            if (shared.isEmpty()) {
                return false;
            }
        }

        int cap = this.maxSubscriptionsPerClient;
        AtomicBoolean accepted = new AtomicBoolean(false);
        clientSubscriptions.compute(clientId, (id, existing) -> {
            Map<String, Integer> map = existing != null ? existing : new ConcurrentHashMap<>();
            if (cap > 0 && !map.containsKey(topicFilter) && map.size() >= cap) {
                accepted.set(false);
                return map;
            }
            map.put(topicFilter, qos);
            accepted.set(true);
            return map;
        });

        if (!accepted.get()) {
            return false;
        }

        if (shared.isPresent()) {
            SharedSubscription sub = shared.get();
            sharedGroupTrees.computeIfAbsent(sub.getGroup(), g -> new SubscriptionTree())
                    .addSubscription(clientId, sub.getTopicFilter(), qos);
        } else {
            subscriptionTree.addSubscription(clientId, topicFilter, qos);
        }

        persistedLocalSubscriptions.remove(clientId);
        log.debug("Added subscription: client={}, topic={}, qos={}", clientId, topicFilter, qos);

        saveToRedis(clientId);
        return true;
    }

    /**
     * Remove a subscription for a client
     *
     * @return true if a subscription existed and was removed
     */
    public boolean removeSubscription(String clientId, String topicFilter) {
        removeFromRoutingTree(clientId, topicFilter);
        boolean removed = false;
        Map<String, Integer> topics = clientSubscriptions.get(clientId);
        if (topics != null) {
            removed = topics.remove(topicFilter) != null;
        }
        Map<String, Integer> persisted = persistedLocalSubscriptions.get(clientId);
        if (persisted != null) {
            persisted.remove(topicFilter);
            if (persisted.isEmpty()) {
                persistedLocalSubscriptions.remove(clientId);
            }
        }
        log.debug("Removed subscription: client={}, topic={}", clientId, topicFilter);

        saveToRedis(clientId);
        return removed;
    }

    private void removeFromRoutingTree(String clientId, String topicFilter) {
        if (SharedSubscription.isSharedFilter(topicFilter)) {
            SharedSubscription.parse(topicFilter).ifPresent(sub -> {
                SubscriptionTree groupTree = sharedGroupTrees.get(sub.getGroup());
                if (groupTree != null) {
                    groupTree.removeSubscription(clientId, sub.getTopicFilter());
                }
            });
        } else {
            subscriptionTree.removeSubscription(clientId, topicFilter);
        }
    }

    /**
     * Remove all subscriptions for a client (both local routing and Redis persistence).
     *
     * @return number of subscriptions removed
     */
    public int removeAllSubscriptions(String clientId) {
        return removeAllSubscriptions(clientId, true);
    }

    /**
     * Remove only local in-memory routing entries for a client while preserving
     * persisted subscriptions in Redis (or local persistent map when Redis is disabled).
     *
     * @return number of local subscriptions removed
     */
    public int removeLocalSubscriptions(String clientId) {
        return removeAllSubscriptions(clientId, false);
    }

    /**
     * Remove all subscriptions for a client.
     *
     * @param clientId        Client identifier
     * @param removeFromRedis If true, also delete persisted subscriptions from Redis
     * @return number of subscriptions removed
     */
    public int removeAllSubscriptions(String clientId, boolean removeFromRedis) {
        Map<String, Integer> topics = clientSubscriptions.remove(clientId);
        int removedCount = 0;
        if (topics != null) {
            removedCount = topics.size();
            for (String topicFilter : topics.keySet()) {
                removeFromRoutingTree(clientId, topicFilter);
            }
            if (!removeFromRedis && resolveRedis() == null && !topics.isEmpty()) {
                persistedLocalSubscriptions.put(clientId, new ConcurrentHashMap<>(topics));
            }
            log.debug("Removed {} subscriptions for client: {} ({} topics)",
                    removeFromRedis ? "all" : "local", clientId, removedCount);
        }

        if (removeFromRedis) {
            persistedLocalSubscriptions.remove(clientId);
            RedisAPI api = resolveRedis();
            if (api != null) {
                String redisKey = SUBSCRIPTION_KEY_PREFIX + clientId;
                api.del(List.of(redisKey))
                        .onFailure(err -> log.error("Failed to delete subscriptions from Redis: {}", err.getMessage()));
            }
        }
        return removedCount;
    }

    /**
     * Find all subscribers matching a topic (local in-memory active routing table).
     * Includes all matching regular subscribers plus one round-robin selected member
     * per matching {@code $share/{group}/{filter}} shared subscription group.
     */
    public Map<String, Integer> findMatchingSubscribers(String topic) {
        Map<String, Integer> result = subscriptionTree.match(topic);
        if (sharedGroupTrees.isEmpty() || topic == null || topic.isEmpty()) {
            return result;
        }

        for (Map.Entry<String, SubscriptionTree> groupEntry : sharedGroupTrees.entrySet()) {
            String group = groupEntry.getKey();
            Map<String, Integer> candidates = groupEntry.getValue().match(topic);
            if (candidates.isEmpty()) {
                continue;
            }

            List<String> sortedClients = new ArrayList<>(candidates.keySet());
            Collections.sort(sortedClients);
            AtomicInteger counter = sharedGroupCounters.computeIfAbsent(group, g -> new AtomicInteger(0));
            int index = Math.floorMod(counter.getAndIncrement(), sortedClients.size());
            String chosenClient = sortedClients.get(index);
            int qos = candidates.get(chosenClient);
            result.merge(chosenClient, qos, Math::max);
        }

        return result;
    }

    /**
     * Find all persisted subscribers matching a topic (from Redis when enabled,
     * or from local persisted subscriptions map when Redis is disabled).
     * Used to enqueue QoS 1/2 messages for disconnected persistent subscribers.
     */
    public Future<Map<String, Integer>> findPersistedMatchingSubscribers(String topic) {
        RedisAPI api = resolveRedis();
        if (api == null) {
            Map<String, Integer> matches = new HashMap<>();
            for (Map.Entry<String, Map<String, Integer>> clientEntry : persistedLocalSubscriptions.entrySet()) {
                String clientId = clientEntry.getKey();
                for (Map.Entry<String, Integer> sub : clientEntry.getValue().entrySet()) {
                    if (SharedSubscription.isSharedFilter(sub.getKey())) {
                        continue;
                    }
                    if (SubscriptionTree.topicMatches(sub.getKey(), topic)) {
                        matches.merge(clientId, sub.getValue(), Math::max);
                    }
                }
            }
            return Future.succeededFuture(matches);
        }

        return api.keys(SUBSCRIPTION_KEY_PREFIX + "*")
                .compose(keysResponse -> {
                    if (keysResponse == null || keysResponse.size() == 0) {
                        return Future.succeededFuture(Collections.<String, Integer>emptyMap());
                    }

                    List<String> keys = new ArrayList<>(keysResponse.size());
                    for (Response key : keysResponse) {
                        keys.add(key.toString());
                    }

                    return api.mget(keys).map(valuesResponse -> {
                        Map<String, Integer> matches = new HashMap<>();
                        if (valuesResponse == null) {
                            return matches;
                        }
                        for (int i = 0; i < valuesResponse.size() && i < keys.size(); i++) {
                            Response value = valuesResponse.get(i);
                            if (value == null) {
                                continue;
                            }
                            String clientId = keys.get(i).substring(SUBSCRIPTION_KEY_PREFIX.length());
                            try {
                                Map<String, Integer> subs = objectMapper.readValue(
                                        value.toString(), new TypeReference<Map<String, Integer>>() {
                                        });
                                for (Map.Entry<String, Integer> sub : subs.entrySet()) {
                                    if (SharedSubscription.isSharedFilter(sub.getKey())) {
                                        continue;
                                    }
                                    if (SubscriptionTree.topicMatches(sub.getKey(), topic)) {
                                        matches.merge(clientId, sub.getValue(), Math::max);
                                    }
                                }
                            } catch (Exception e) {
                                log.warn("Failed to deserialize persisted subscriptions for {}: {}",
                                        clientId, e.getMessage());
                            }
                        }
                        return matches;
                    });
                });
    }

    /**
     * Get all subscriptions for a client
     */
    public Set<String> getClientSubscriptions(String clientId) {
        Map<String, Integer> subs = clientSubscriptions.get(clientId);
        return subs != null ? subs.keySet() : Collections.emptySet();
    }

    /**
     * Get all subscriptions with QoS for a client
     */
    public Map<String, Integer> getClientSubscriptionsWithQos(String clientId) {
        return clientSubscriptions.getOrDefault(clientId, Collections.emptyMap());
    }

    /**
     * Check if a topic matches a filter
     */
    public static boolean topicMatches(String topicFilter, String topic) {
        return SubscriptionTree.topicMatches(topicFilter, topic);
    }

    /**
     * Save client subscriptions to Redis
     */
    private void saveToRedis(String clientId) {
        RedisAPI api = resolveRedis();
        if (api == null)
            return;

        String redisKey = SUBSCRIPTION_KEY_PREFIX + clientId;
        Map<String, Integer> subs = clientSubscriptions.get(clientId);

        if (subs == null || subs.isEmpty()) {
            api.del(List.of(redisKey))
                    .onFailure(err -> log.error("Failed to delete subscriptions from Redis: {}", err.getMessage()));
            return;
        }

        try {
            String json = objectMapper.writeValueAsString(subs);
            api.set(List.of(redisKey, json))
                    .onFailure(err -> log.error("Failed to save subscriptions to Redis: {}", err.getMessage()));
        } catch (JsonProcessingException e) {
            log.error("Failed to serialize subscriptions", e);
        }
    }
}
