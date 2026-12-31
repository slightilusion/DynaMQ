package org.dynabot.subscription;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.redis.client.RedisAPI;
import io.vertx.redis.client.RedisConnection;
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
 * Persists subscriptions to Redis for Admin API access and maintains a local
 * in-memory offline {@link SubscriptionTree} synced across cluster nodes via Redis Pub/Sub.
 */
@Slf4j
public class SubscriptionManager {

    private static final String SUBSCRIPTION_KEY_PREFIX = "dynamq:subscriptions:";
    /**
     * Redis Set tracking clientIds of disconnected persistent clients with non-shared subscriptions.
     * Deliberately uses a distinct prefix from {@code dynamq:subscriptions:} so Admin API SCANs
     * on {@code dynamq:subscriptions:*} never see this index key.
     */
    public static final String OFFLINE_CLIENTS_KEY = "dynamq:offline-subscriptions:clients";
    public static final String OFFLINE_SYNC_CHANNEL = "dynamq:offline-subscriptions:sync";

    private static final int SSCAN_COUNT = 200;
    private static final int HYDRATION_BATCH_SIZE = 100;
    private static final long DEFAULT_PUBSUB_INITIAL_BACKOFF_MS = 1000L;
    private static final long DEFAULT_PUBSUB_MAX_BACKOFF_MS = 30000L;

    private final Vertx vertx;
    private final String nodeId;
    private final SubscriptionTree subscriptionTree;
    private final SubscriptionTree offlineSubscriptionTree = new SubscriptionTree();
    private final Object offlineTrieLock = new Object();
    // Guarded by offlineTrieLock; tracks filters currently inserted in offlineSubscriptionTree per client
    private final Map<String, Map<String, Integer>> offlineClientSubscriptions = new HashMap<>();
    private boolean hydrating = false;
    private boolean hydrationPending = false;
    private final Set<String> touchedDuringHydration = new HashSet<>();

    private final ConcurrentHashMap<String, SubscriptionTree> sharedGroupTrees = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicInteger> sharedGroupCounters = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Map<String, Integer>> clientSubscriptions = new ConcurrentHashMap<>();

    private volatile int maxSubscriptionsPerClient;
    private volatile RedisAPI redis;
    private volatile ResilientRedisClient redisClient;
    private final ObjectMapper objectMapper = org.dynabot.util.JsonUtils.getMapper();

    private final AtomicBoolean stopped = new AtomicBoolean(false);
    private final AtomicBoolean pubSubConnecting = new AtomicBoolean(false);
    private final AtomicBoolean pubSubReconnectScheduled = new AtomicBoolean(false);
    private final AtomicInteger pubSubReconnectAttempts = new AtomicInteger(0);
    private volatile RedisConnection offlinePubSubConnection;
    private volatile Long pubSubReconnectTimerId;
    private volatile long pubSubInitialBackoffMs = DEFAULT_PUBSUB_INITIAL_BACKOFF_MS;
    private volatile long pubSubMaxBackoffMs = DEFAULT_PUBSUB_MAX_BACKOFF_MS;

    public static SubscriptionManager create(Vertx vertx) {
        return new SubscriptionManager(vertx, 0, defaultNodeId());
    }

    public static SubscriptionManager create(Vertx vertx, AppConfig config) {
        int cap = config != null ? config.getMaxSubscriptionsPerClient() : 0;
        String node = (config != null && config.getNodeName() != null && !config.getNodeName().isEmpty())
                ? config.getNodeName()
                : defaultNodeId();
        return new SubscriptionManager(vertx, cap, node);
    }

    private static String defaultNodeId() {
        return "node-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private SubscriptionManager(Vertx vertx, int maxSubscriptionsPerClient, String nodeId) {
        this.vertx = vertx;
        this.nodeId = nodeId;
        this.subscriptionTree = new SubscriptionTree();
        this.maxSubscriptionsPerClient = Math.max(0, maxSubscriptionsPerClient);
    }

    String getNodeId() {
        return nodeId;
    }

    void setPubSubBackoffForTest(long initialBackoffMs, long maxBackoffMs) {
        this.pubSubInitialBackoffMs = Math.max(1L, initialBackoffMs);
        this.pubSubMaxBackoffMs = Math.max(this.pubSubInitialBackoffMs, maxBackoffMs);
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
     * Set shared ResilientRedisClient for persistence and cross-node offline trie Pub/Sub sync.
     */
    public void setRedisClient(ResilientRedisClient redisClient) {
        this.redisClient = redisClient;
        log.info("SubscriptionManager shared ResilientRedisClient persistence enabled");
        if (redisClient != null && !stopped.get()) {
            startOfflineSync();
        }
    }

    private RedisAPI resolveRedis() {
        if (redis != null) {
            return redis;
        }
        return redisClient != null ? redisClient.api() : null;
    }

    /**
     * Stop background Redis Pub/Sub connections and pending reconnect timers.
     */
    public void stop() {
        stopped.set(true);
        Long timerId = pubSubReconnectTimerId;
        if (timerId != null && vertx != null) {
            vertx.cancelTimer(timerId);
            pubSubReconnectTimerId = null;
        }
        pubSubReconnectScheduled.set(false);
        pubSubConnecting.set(false);
        RedisConnection conn = this.offlinePubSubConnection;
        this.offlinePubSubConnection = null;
        if (conn != null) {
            try {
                conn.close();
            } catch (Exception e) {
                log.debug("Error closing offline subscription Pub/Sub connection: {}", e.getMessage());
            }
        }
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

        removeOfflineClientLocal(clientId);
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
        removeOfflineSubscriptionLocal(clientId, topicFilter);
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
     * Remove all subscriptions for a client (both local routing, offline trie, and Redis persistence).
     *
     * @return number of subscriptions removed
     */
    public int removeAllSubscriptions(String clientId) {
        return removeAllSubscriptions(clientId, true);
    }

    /**
     * Remove local active routing entries for a disconnected persistent client while preserving
     * persisted subscriptions in Redis and registering non-shared filters in the offline trie
     * and Redis offline index.
     *
     * @return number of local subscriptions removed
     */
    public int removeLocalSubscriptions(String clientId) {
        return removeAllSubscriptions(clientId, false);
    }

    /**
     * Remove only local active routing entries for a client without touching the offline trie
     * or Redis persistence. Used during duplicate clientId takeover disconnects so an actively
     * reconnecting client is never added to the offline trie.
     *
     * @return number of local active subscriptions removed
     */
    public int removeLocalRoutingOnly(String clientId) {
        Map<String, Integer> topics = clientSubscriptions.remove(clientId);
        int removedCount = 0;
        if (topics != null) {
            removedCount = topics.size();
            for (String topicFilter : topics.keySet()) {
                removeFromRoutingTree(clientId, topicFilter);
            }
            log.debug("Removed local active routing only for client: {} ({} topics)", clientId, removedCount);
        }
        return removedCount;
    }

    /**
     * Mark a client as online: remove it from the local offline trie, remove its entry from the
     * Redis offline client index, and publish a remove event on Redis Pub/Sub so other cluster
     * nodes evict it from their offline tries.
     */
    public void markClientOnline(String clientId) {
        if (clientId == null || clientId.isEmpty()) {
            return;
        }
        boolean removedLocally = removeOfflineClientLocal(clientId);

        RedisAPI api = resolveRedis();
        if (api == null) {
            return;
        }

        api.srem(List.of(OFFLINE_CLIENTS_KEY, clientId))
                .onSuccess(res -> {
                    boolean removedInRedis = res != null && res.toInteger() > 0;
                    if (removedLocally || removedInRedis) {
                        publishOfflineRemove(api, clientId, nodeId);
                    }
                })
                .onFailure(err -> {
                    log.warn("Failed to remove offline client {} from Redis index: {}",
                            clientId, err.getMessage());
                    if (removedLocally) {
                        publishOfflineRemove(api, clientId, nodeId);
                    }
                });
    }

    /**
     * Remove all subscriptions for a client.
     *
     * @param clientId        Client identifier
     * @param removeFromRedis If true, also delete persisted subscriptions from Redis and evict from offline trie;
     *                        if false, move non-shared subscriptions to the offline trie and Redis offline index.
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
            log.debug("Removed {} subscriptions for client: {} ({} topics)",
                    removeFromRedis ? "all" : "local", clientId, removedCount);
        }

        if (removeFromRedis) {
            RedisAPI api = resolveRedis();
            if (api != null) {
                String redisKey = SUBSCRIPTION_KEY_PREFIX + clientId;
                api.del(List.of(redisKey))
                        .onFailure(err -> log.error("Failed to delete subscriptions from Redis: {}", err.getMessage()));
            }
            markClientOnline(clientId);
        } else if (topics != null && !topics.isEmpty()) {
            Map<String, Integer> nonShared = filterNonSharedSubscriptions(topics);
            if (!nonShared.isEmpty()) {
                registerOfflineClient(clientId, nonShared);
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
     * Find all disconnected persistent subscribers matching a topic using the local in-memory
     * offline {@link SubscriptionTree} in O(topic levels) time with zero Redis round-trips.
     */
    public Future<Map<String, Integer>> findPersistedMatchingSubscribers(String topic) {
        return Future.succeededFuture(offlineSubscriptionTree.match(topic));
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
     * Publish an offline client removal event on Redis Pub/Sub.
     * Used by {@code AdminController} and {@code RedisSessionManager} when deleting sessions directly in Redis.
     */
    public static Future<Void> publishOfflineRemove(RedisAPI api, String clientId, String sourceNode) {
        if (api == null || clientId == null || clientId.isEmpty()) {
            return Future.succeededFuture();
        }
        JsonObject event = new JsonObject()
                .put("action", "remove")
                .put("clientId", clientId)
                .put("sourceNode", sourceNode != null ? sourceNode : "");
        return api.publish(OFFLINE_SYNC_CHANNEL, event.encode())
                .onFailure(err -> log.warn("Failed to publish offline remove event for {}: {}",
                        clientId, err.getMessage()))
                .mapEmpty();
    }

    private void registerOfflineClient(String clientId, Map<String, Integer> nonSharedSubs) {
        putOfflineClientLocal(clientId, nonSharedSubs);

        RedisAPI api = resolveRedis();
        if (api == null) {
            return;
        }

        api.sadd(List.of(OFFLINE_CLIENTS_KEY, clientId))
                .onFailure(err -> log.warn("Failed to register offline client {} in Redis index: {}",
                        clientId, err.getMessage()));
        publishOfflineAdd(api, clientId, nonSharedSubs);
    }

    private void publishOfflineAdd(RedisAPI api, String clientId, Map<String, Integer> nonSharedSubs) {
        JsonObject subsJson = new JsonObject();
        for (Map.Entry<String, Integer> entry : nonSharedSubs.entrySet()) {
            subsJson.put(entry.getKey(), entry.getValue());
        }
        JsonObject event = new JsonObject()
                .put("action", "add")
                .put("clientId", clientId)
                .put("subscriptions", subsJson)
                .put("sourceNode", nodeId);
        api.publish(OFFLINE_SYNC_CHANNEL, event.encode())
                .onFailure(err -> log.warn("Failed to publish offline add event for {}: {}",
                        clientId, err.getMessage()));
    }

    private static Map<String, Integer> filterNonSharedSubscriptions(Map<String, Integer> topics) {
        Map<String, Integer> result = new HashMap<>();
        for (Map.Entry<String, Integer> entry : topics.entrySet()) {
            String filter = entry.getKey();
            Integer qos = entry.getValue();
            if (filter != null && !filter.isEmpty() && qos != null
                    && !SharedSubscription.isSharedFilter(filter)) {
                result.put(filter, qos);
            }
        }
        return result;
    }

    private void putOfflineClientLocal(String clientId, Map<String, Integer> nonSharedSubs) {
        if (clientId == null || clientId.isEmpty()) {
            return;
        }
        synchronized (offlineTrieLock) {
            if (hydrating) {
                touchedDuringHydration.add(clientId);
            }
            removeOfflineClientLocked(clientId);
            if (nonSharedSubs != null && !nonSharedSubs.isEmpty()) {
                Map<String, Integer> copy = new HashMap<>();
                for (Map.Entry<String, Integer> entry : nonSharedSubs.entrySet()) {
                    String filter = entry.getKey();
                    Integer qos = entry.getValue();
                    if (filter != null && !filter.isEmpty() && qos != null
                            && !SharedSubscription.isSharedFilter(filter)) {
                        copy.put(filter, qos);
                        offlineSubscriptionTree.addSubscription(clientId, filter, qos);
                    }
                }
                if (!copy.isEmpty()) {
                    offlineClientSubscriptions.put(clientId, copy);
                }
            }
        }
    }

    private boolean removeOfflineClientLocal(String clientId) {
        if (clientId == null || clientId.isEmpty()) {
            return false;
        }
        synchronized (offlineTrieLock) {
            if (hydrating) {
                touchedDuringHydration.add(clientId);
            }
            return removeOfflineClientLocked(clientId);
        }
    }

    private void removeOfflineSubscriptionLocal(String clientId, String topicFilter) {
        if (clientId == null || topicFilter == null || topicFilter.isEmpty()) {
            return;
        }
        synchronized (offlineTrieLock) {
            if (hydrating) {
                touchedDuringHydration.add(clientId);
            }
            Map<String, Integer> existing = offlineClientSubscriptions.get(clientId);
            if (existing != null && existing.remove(topicFilter) != null) {
                offlineSubscriptionTree.removeSubscription(clientId, topicFilter);
                if (existing.isEmpty()) {
                    offlineClientSubscriptions.remove(clientId);
                }
            }
        }
    }

    private boolean removeOfflineClientLocked(String clientId) {
        Map<String, Integer> existing = offlineClientSubscriptions.remove(clientId);
        if (existing == null) {
            return false;
        }
        for (String filter : existing.keySet()) {
            offlineSubscriptionTree.removeSubscription(clientId, filter);
        }
        return true;
    }

    /**
     * Start or reconnect the Redis Pub/Sub subscriber for offline subscription trie sync.
     */
    private void startOfflineSync() {
        ResilientRedisClient client = this.redisClient;
        if (client == null || stopped.get() || !pubSubConnecting.compareAndSet(false, true)) {
            return;
        }

        client.createPubSubConnection()
                .onSuccess(conn -> {
                    pubSubConnecting.set(false);
                    if (stopped.get()) {
                        closeQuietly(conn);
                        return;
                    }
                    attachOfflinePubSubConnection(conn);
                })
                .onFailure(err -> {
                    pubSubConnecting.set(false);
                    log.warn("Failed to connect to Redis for offline subscription sync: {}", err.getMessage());
                    schedulePubSubReconnect();
                });
    }

    /**
     * Attach a Redis Pub/Sub connection to {@link #OFFLINE_SYNC_CHANNEL}, wire disconnect recovery,
     * and trigger non-blocking background hydration once subscribed. Package-private for testing.
     */
    void attachOfflinePubSubConnection(RedisConnection conn) {
        if (conn == null || stopped.get()) {
            return;
        }
        this.offlinePubSubConnection = conn;
        pubSubReconnectAttempts.set(0);
        pubSubReconnectScheduled.set(false);

        conn.handler(message -> {
            if (message != null && message.size() >= 3) {
                String type = message.get(0).toString();
                if ("message".equals(type)) {
                    String channel = message.get(1).toString();
                    if (OFFLINE_SYNC_CHANNEL.equals(channel)) {
                        handleOfflineSyncMessage(message.get(2).toString());
                    }
                }
            }
        });

        conn.exceptionHandler(err -> {
            log.warn("Offline subscription Pub/Sub connection error: {}", err.getMessage());
            handlePubSubDisconnect(conn);
        });

        conn.endHandler(v -> {
            log.warn("Offline subscription Pub/Sub connection closed");
            handlePubSubDisconnect(conn);
        });

        RedisAPI.api(conn).subscribe(List.of(OFFLINE_SYNC_CHANNEL))
                .onSuccess(v -> {
                    log.info("Subscribed to offline subscription sync channel: {}", OFFLINE_SYNC_CHANNEL);
                    hydrateOfflineSubscriptions();
                })
                .onFailure(err -> {
                    log.warn("Failed to subscribe to offline subscription sync channel {}: {}",
                            OFFLINE_SYNC_CHANNEL, err.getMessage());
                    handlePubSubDisconnect(conn);
                });
    }

    private void handlePubSubDisconnect(RedisConnection brokenConn) {
        if (stopped.get()) {
            closeQuietly(brokenConn);
            return;
        }
        if (this.offlinePubSubConnection == brokenConn) {
            this.offlinePubSubConnection = null;
            closeQuietly(brokenConn);
            schedulePubSubReconnect();
        }
    }

    private void schedulePubSubReconnect() {
        if (stopped.get() || vertx == null || redisClient == null
                || !pubSubReconnectScheduled.compareAndSet(false, true)) {
            return;
        }

        int attempt = pubSubReconnectAttempts.incrementAndGet();
        long shift = Math.min(attempt - 1, 30);
        long delay = Math.min(pubSubInitialBackoffMs * (1L << shift), pubSubMaxBackoffMs);
        log.info("Scheduling offline subscription Pub/Sub reconnect attempt {} in {}ms", attempt, delay);

        pubSubReconnectTimerId = vertx.setTimer(delay, id -> {
            pubSubReconnectTimerId = null;
            pubSubReconnectScheduled.set(false);
            if (!stopped.get() && offlinePubSubConnection == null) {
                startOfflineSync();
            }
        });
    }

    private static void closeQuietly(RedisConnection conn) {
        if (conn != null) {
            try {
                conn.close();
            } catch (Exception e) {
                log.debug("Error closing Redis Pub/Sub connection: {}", e.getMessage());
            }
        }
    }

    /**
     * Handle an incoming offline subscription sync message from Redis Pub/Sub.
     * Package-private for testing.
     */
    void handleOfflineSyncMessage(String payload) {
        if (payload == null || payload.isEmpty()) {
            return;
        }
        try {
            JsonObject msg = new JsonObject(payload);
            String sourceNode = msg.getString("sourceNode");
            if (nodeId.equals(sourceNode)) {
                return;
            }

            String action = msg.getString("action");
            String clientId = msg.getString("clientId");
            if (clientId == null || clientId.isEmpty()) {
                return;
            }

            if ("add".equals(action)) {
                JsonObject subsObj = msg.getJsonObject("subscriptions");
                if (subsObj == null || subsObj.isEmpty()) {
                    return;
                }
                Map<String, Integer> nonShared = new HashMap<>();
                for (String filter : subsObj.fieldNames()) {
                    if (SharedSubscription.isSharedFilter(filter)) {
                        continue;
                    }
                    Object val = subsObj.getValue(filter);
                    if (val instanceof Number) {
                        nonShared.put(filter, ((Number) val).intValue());
                    }
                }
                if (!nonShared.isEmpty()) {
                    putOfflineClientLocal(clientId, nonShared);
                    log.debug("Synced offline add for client={} ({} filters) from node={}",
                            clientId, nonShared.size(), sourceNode);
                }
            } else if ("remove".equals(action)) {
                removeOfflineClientLocal(clientId);
                log.debug("Synced offline remove for client={} from node={}", clientId, sourceNode);
            }
        } catch (Exception e) {
            log.warn("Failed to process offline subscription sync message: {}", e.getMessage());
        }
    }

    /**
     * Hydrate the in-memory offline subscription trie from the Redis offline client set
     * ({@link #OFFLINE_CLIENTS_KEY}) using non-blocking cursor-based {@code SSCAN} and batched
     * {@code MGET} reads (never {@code KEYS}). JSON deserialization runs off the event loop when
     * Vert.x is available.
     */
    public Future<Void> hydrateOfflineSubscriptions() {
        RedisAPI api = resolveRedis();
        if (api == null || stopped.get()) {
            return Future.succeededFuture();
        }

        synchronized (offlineTrieLock) {
            if (hydrating) {
                hydrationPending = true;
                return Future.succeededFuture();
            }
            hydrating = true;
            hydrationPending = false;
            touchedDuringHydration.clear();
        }

        Map<String, Map<String, Integer>> hydrated = new HashMap<>();
        return scanOfflineClients(api, "0", hydrated)
                .onSuccess(v -> {
                    boolean runAgain;
                    synchronized (offlineTrieLock) {
                        List<String> staleClients = new ArrayList<>();
                        for (String existingClient : offlineClientSubscriptions.keySet()) {
                            if (!hydrated.containsKey(existingClient)
                                    && !touchedDuringHydration.contains(existingClient)) {
                                staleClients.add(existingClient);
                            }
                        }
                        for (String staleClient : staleClients) {
                            removeOfflineClientLocked(staleClient);
                        }

                        for (Map.Entry<String, Map<String, Integer>> entry : hydrated.entrySet()) {
                            String clientId = entry.getKey();
                            if (touchedDuringHydration.contains(clientId)) {
                                continue;
                            }
                            removeOfflineClientLocked(clientId);
                            Map<String, Integer> subs = entry.getValue();
                            if (!subs.isEmpty()) {
                                Map<String, Integer> copy = new HashMap<>(subs);
                                for (Map.Entry<String, Integer> sub : copy.entrySet()) {
                                    offlineSubscriptionTree.addSubscription(clientId, sub.getKey(), sub.getValue());
                                }
                                offlineClientSubscriptions.put(clientId, copy);
                            }
                        }

                        hydrating = false;
                        touchedDuringHydration.clear();
                        runAgain = hydrationPending && !stopped.get();
                        hydrationPending = false;
                    }
                    log.info("Hydrated offline subscription trie with {} offline clients", hydrated.size());
                    if (runAgain) {
                        hydrateOfflineSubscriptions();
                    }
                })
                .onFailure(err -> {
                    boolean runAgain;
                    synchronized (offlineTrieLock) {
                        hydrating = false;
                        touchedDuringHydration.clear();
                        runAgain = hydrationPending && !stopped.get();
                        hydrationPending = false;
                    }
                    log.warn("Failed to hydrate offline subscription trie from Redis: {}", err.getMessage());
                    if (runAgain) {
                        hydrateOfflineSubscriptions();
                    }
                });
    }

    private Future<Void> scanOfflineClients(RedisAPI api, String cursor,
            Map<String, Map<String, Integer>> hydrated) {
        if (stopped.get()) {
            return Future.succeededFuture();
        }
        return api.sscan(List.of(OFFLINE_CLIENTS_KEY, cursor, "COUNT", String.valueOf(SSCAN_COUNT)))
                .compose(resp -> {
                    if (resp == null || resp.size() < 2) {
                        return Future.succeededFuture();
                    }
                    String nextCursor = resp.get(0) != null ? resp.get(0).toString() : "0";
                    Response membersResp = resp.get(1);
                    List<String> batchClients = new ArrayList<>();
                    if (membersResp != null) {
                        for (Response member : membersResp) {
                            if (member != null) {
                                String cid = member.toString();
                                if (!cid.isEmpty()) {
                                    batchClients.add(cid);
                                }
                            }
                        }
                    }

                    return loadOfflineClientBatches(api, batchClients, 0, hydrated)
                            .compose(ignored -> {
                                if ("0".equals(nextCursor) || stopped.get()) {
                                    return Future.succeededFuture();
                                }
                                return scanOfflineClients(api, nextCursor, hydrated);
                            });
                });
    }

    private Future<Void> loadOfflineClientBatches(RedisAPI api, List<String> clients, int offset,
            Map<String, Map<String, Integer>> hydrated) {
        if (offset >= clients.size() || stopped.get()) {
            return Future.succeededFuture();
        }
        int end = Math.min(offset + HYDRATION_BATCH_SIZE, clients.size());
        List<String> slice = clients.subList(offset, end);
        List<String> keys = new ArrayList<>(slice.size());
        for (String clientId : slice) {
            keys.add(SUBSCRIPTION_KEY_PREFIX + clientId);
        }

        return api.mget(keys)
                .compose(valuesResp -> {
                    List<String> rawValues = new ArrayList<>(slice.size());
                    for (int i = 0; i < slice.size(); i++) {
                        Response val = (valuesResp != null && i < valuesResp.size()) ? valuesResp.get(i) : null;
                        rawValues.add(val != null ? val.toString() : null);
                    }
                    return parseHydrationBatch(slice, rawValues);
                })
                .compose(parsed -> {
                    hydrated.putAll(parsed.validSubscriptions);
                    if (!parsed.staleClients.isEmpty()) {
                        List<String> sremArgs = new ArrayList<>(parsed.staleClients.size() + 1);
                        sremArgs.add(OFFLINE_CLIENTS_KEY);
                        sremArgs.addAll(parsed.staleClients);
                        api.srem(sremArgs)
                                .onFailure(err -> log.debug("Failed to prune stale offline clients: {}",
                                        err.getMessage()));
                    }
                    return loadOfflineClientBatches(api, clients, end, hydrated);
                });
    }

    private static final class ParsedBatch {
        final Map<String, Map<String, Integer>> validSubscriptions = new HashMap<>();
        final List<String> staleClients = new ArrayList<>();
    }

    private Future<ParsedBatch> parseHydrationBatch(List<String> clientIds, List<String> rawValues) {
        if (vertx != null) {
            return vertx.executeBlocking(() -> deserializeHydrationBatch(clientIds, rawValues), false);
        }
        return Future.succeededFuture(deserializeHydrationBatch(clientIds, rawValues));
    }

    private ParsedBatch deserializeHydrationBatch(List<String> clientIds, List<String> rawValues) {
        ParsedBatch batch = new ParsedBatch();
        for (int i = 0; i < clientIds.size(); i++) {
            String clientId = clientIds.get(i);
            String raw = rawValues.get(i);
            if (raw == null || raw.isEmpty()) {
                batch.staleClients.add(clientId);
                continue;
            }
            try {
                Map<String, Integer> subs = objectMapper.readValue(
                        raw, new TypeReference<Map<String, Integer>>() {
                        });
                Map<String, Integer> nonShared = filterNonSharedSubscriptions(subs);
                if (!nonShared.isEmpty()) {
                    batch.validSubscriptions.put(clientId, nonShared);
                } else {
                    batch.staleClients.add(clientId);
                }
            } catch (Exception e) {
                log.warn("Failed to deserialize persisted subscriptions during hydration for {}: {}",
                        clientId, e.getMessage());
            }
        }
        return batch;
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
