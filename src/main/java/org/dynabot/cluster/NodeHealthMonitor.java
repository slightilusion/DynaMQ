package org.dynabot.cluster;

import io.netty.handler.codec.mqtt.MqttQoS;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;
import io.vertx.redis.client.RedisAPI;
import io.vertx.redis.client.Response;
import lombok.extern.slf4j.Slf4j;
import org.dynabot.config.AppConfig;
import org.dynabot.metrics.MetricsVerticle;
import org.dynabot.session.RedisSessionManager;
import org.dynabot.session.ResilientRedisClient;
import org.dynabot.session.SessionManager;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Node health monitor for cluster management.
 * Publishes heartbeats, tracks active nodes, cleans up stale connection state
 * on node failure, and delivers Last Will and Testament (LWT) messages in a
 * cluster-safe, idempotent manner.
 */
@Slf4j
public class NodeHealthMonitor {

    private static final String NODE_HEARTBEAT_KEY_PREFIX = "dynamq:node:";
    private static final String NODE_METRICS_KEY_PREFIX = "dynamq:node:metrics:";
    private static final String ACTIVE_NODES_KEY = "dynamq:nodes:active";
    private static final long HEARTBEAT_INTERVAL_MS = 5000; // 5 seconds
    private static final long NODE_TIMEOUT_SECONDS = 15; // 15 seconds
    private static final int FAILOVER_SCAN_COUNT = 100;

    /**
     * Atomically verifies that KEYS[1] (dynamq:connection:&lt;clientId&gt;) still matches
     * the exact expected value ARGV[1] (&lt;failedNodeId&gt;:&lt;connectionId&gt;), deletes it,
     * removes ARGV[2] (clientId) from KEYS[2] (dynamq:connections:active), and atomically
     * pops KEYS[3] (dynamq:lwt:&lt;clientId&gt;).
     *
     * Returns {1, lwtJsonOrEmpty} if this node won the atomic claim, or {0, ""} if the
     * client already reconnected to a healthy node or another surviving node already claimed it.
     */
    static final String CLAIM_FAILED_CONNECTION_SCRIPT =
            "local conn = redis.call('get', KEYS[1]) " +
            "if conn ~= ARGV[1] then " +
            "    return {0, ''} " +
            "end " +
            "redis.call('del', KEYS[1]) " +
            "redis.call('srem', KEYS[2], ARGV[2]) " +
            "local lwt = redis.call('get', KEYS[3]) " +
            "if lwt then " +
            "    redis.call('del', KEYS[3]) " +
            "    return {1, lwt} " +
            "end " +
            "return {1, ''}";

    private final Vertx vertx;
    private final ResilientRedisClient redisClient;
    private final RedisAPI directRedis;
    private final AppConfig config;
    private final SessionManager sessionManager;
    private final WillMessagePublisher willMessagePublisher;
    private final String nodeId;

    private Long heartbeatTimerId;
    private Long checkTimerId;

    // Track known nodes and their last seen time
    private final ConcurrentHashMap<String, Instant> knownNodes = new ConcurrentHashMap<>();

    // Listeners for node events
    private final List<NodeEventListener> listeners = new ArrayList<>();

    public NodeHealthMonitor(Vertx vertx, AppConfig config, SessionManager sessionManager) {
        this(vertx, config, sessionManager, (WillMessagePublisher) null);
    }

    public NodeHealthMonitor(Vertx vertx, AppConfig config, SessionManager sessionManager,
            WillMessagePublisher willMessagePublisher) {
        this.vertx = vertx;
        this.config = config;
        this.sessionManager = sessionManager;
        this.willMessagePublisher = willMessagePublisher;
        this.nodeId = config.getNodeName();
        this.redisClient = ResilientRedisClient.getShared(vertx, config);
        this.directRedis = null;

        log.info("NodeHealthMonitor initialized for node: {} with shared client", nodeId);
    }

    /**
     * Constructor for testing with an injected RedisAPI.
     */
    public NodeHealthMonitor(Vertx vertx, AppConfig config, SessionManager sessionManager, RedisAPI directRedis) {
        this(vertx, config, sessionManager, directRedis, null);
    }

    /**
     * Constructor for testing with an injected RedisAPI and WillMessagePublisher.
     */
    public NodeHealthMonitor(Vertx vertx, AppConfig config, SessionManager sessionManager,
            RedisAPI directRedis, WillMessagePublisher willMessagePublisher) {
        this.vertx = vertx;
        this.config = config;
        this.sessionManager = sessionManager;
        this.willMessagePublisher = willMessagePublisher;
        this.nodeId = config.getNodeName();
        this.redisClient = null;
        this.directRedis = directRedis;
    }

    private RedisAPI redis() {
        return directRedis != null ? directRedis : (redisClient != null ? redisClient.api() : null);
    }

    /**
     * Start the health monitor
     */
    public void start() {
        // Register this node
        registerNode();

        // Start heartbeat timer
        heartbeatTimerId = vertx.setPeriodic(HEARTBEAT_INTERVAL_MS, id -> publishHeartbeat());

        // Start node check timer
        checkTimerId = vertx.setPeriodic(HEARTBEAT_INTERVAL_MS * 2, id -> checkNodes());

        log.info("Node health monitor started for node: {}", nodeId);
    }

    /**
     * Stop the health monitor and await Redis node unregistration.
     */
    public Future<Void> stop() {
        if (heartbeatTimerId != null) {
            vertx.cancelTimer(heartbeatTimerId);
            heartbeatTimerId = null;
        }
        if (checkTimerId != null) {
            vertx.cancelTimer(checkTimerId);
            checkTimerId = null;
        }

        // Unregister this node and return Future so shutdown can await completion
        return unregisterNode()
                .onComplete(ar -> log.info("Node health monitor stopped for node: {}", nodeId));
    }

    /**
     * Register this node in Redis
     */
    private void registerNode() {
        RedisAPI api = redis();
        if (api == null) {
            return;
        }
        String nodeKey = NODE_HEARTBEAT_KEY_PREFIX + nodeId;
        long timestamp = Instant.now().toEpochMilli();

        // Set node heartbeat with TTL
        api.setex(nodeKey, String.valueOf(NODE_TIMEOUT_SECONDS), String.valueOf(timestamp))
                .compose(v -> api.sadd(List.of(ACTIVE_NODES_KEY, nodeId)))
                .onSuccess(v -> log.debug("Node registered: {}", nodeId))
                .onFailure(err -> log.error("Failed to register node", err));
    }

    /**
     * Unregister this node from Redis
     */
    private Future<Void> unregisterNode() {
        RedisAPI api = redis();
        if (api == null) {
            return Future.succeededFuture();
        }
        String nodeKey = NODE_HEARTBEAT_KEY_PREFIX + nodeId;
        String metricsKey = NODE_METRICS_KEY_PREFIX + nodeId;

        return api.del(List.of(nodeKey, metricsKey))
                .compose(v -> api.srem(List.of(ACTIVE_NODES_KEY, nodeId)))
                .onSuccess(v -> log.debug("Node unregistered: {}", nodeId))
                .onFailure(err -> log.error("Failed to unregister node", err))
                .mapEmpty();
    }

    /**
     * Publish heartbeat to Redis along with memory metrics
     */
    private void publishHeartbeat() {
        RedisAPI api = redis();
        if (api == null) {
            return;
        }
        String nodeKey = NODE_HEARTBEAT_KEY_PREFIX + nodeId;
        long timestamp = Instant.now().toEpochMilli();

        // Collect memory metrics
        Runtime runtime = Runtime.getRuntime();
        long totalMemory = runtime.totalMemory();
        long freeMemory = runtime.freeMemory();
        long usedMemory = totalMemory - freeMemory;
        long maxMemory = runtime.maxMemory();
        int usedPercent = (int) (usedMemory * 100 / maxMemory);

        // Store heartbeat timestamp
        api.setex(nodeKey, String.valueOf(NODE_TIMEOUT_SECONDS), String.valueOf(timestamp))
                .onSuccess(v -> log.trace("Heartbeat published for node: {}", nodeId))
                .onFailure(err -> log.error("Failed to publish heartbeat", err));

        // Store node metrics in Redis
        String metricsKey = NODE_METRICS_KEY_PREFIX + nodeId;
        JsonObject metrics = new JsonObject()
                .put("used", usedMemory)
                .put("total", totalMemory)
                .put("max", maxMemory)
                .put("free", freeMemory)
                .put("usedPercent", usedPercent)
                .put("timestamp", timestamp);

        api.setex(metricsKey, String.valueOf(NODE_TIMEOUT_SECONDS), metrics.encode())
                .onFailure(err -> log.error("Failed to store node metrics", err));
    }

    /**
     * Check all known nodes for failures
     */
    private void checkNodes() {
        RedisAPI api = redis();
        if (api == null) {
            return;
        }
        // Get all registered nodes
        api.smembers(ACTIVE_NODES_KEY)
                .onSuccess(response -> {
                    Set<String> registeredNodes = new HashSet<>();
                    if (response != null) {
                        for (int i = 0; i < response.size(); i++) {
                            registeredNodes.add(response.get(i).toString());
                        }
                    }

                    // Check each node's heartbeat
                    for (String node : registeredNodes) {
                        if (node.equals(nodeId)) {
                            continue; // Skip self
                        }

                        checkNodeHealth(node);
                    }
                })
                .onFailure(err -> log.error("Failed to get registered nodes", err));
    }

    /**
     * Check health of a specific node
     */
    private void checkNodeHealth(String targetNodeId) {
        RedisAPI api = redis();
        if (api == null) {
            return;
        }
        String nodeKey = NODE_HEARTBEAT_KEY_PREFIX + targetNodeId;

        api.get(nodeKey)
                .onSuccess(response -> {
                    if (response == null) {
                        // Node heartbeat expired, node is considered dead
                        handleNodeFailure(targetNodeId)
                                .onFailure(err -> log.error("Error during failover cleanup for node {}: {}",
                                        targetNodeId, err.getMessage()));
                    } else {
                        // Check if this is a new node before updating
                        boolean isNewNode = !knownNodes.containsKey(targetNodeId);

                        // Node is alive, update last seen time
                        knownNodes.put(targetNodeId, Instant.now());

                        if (isNewNode) {
                            // New node discovered
                            log.info("Node discovered: {}", targetNodeId);
                            notifyNodeJoined(targetNodeId);
                        }
                    }
                })
                .onFailure(err -> log.error("Failed to check node health: {}", targetNodeId, err));
    }

    /**
     * Handle cluster node failure:
     * 1. Remove failed node from active cluster membership and clean up stale node metrics.
     * 2. Notify NodeEventListeners.
     * 3. Scan Redis connection keys using non-blocking SCAN, atomically claim &amp; delete
     *    stale connections belonging to the failed node (preserving clients on healthy nodes
     *    or already reconnected clients), and publish Last Will (LWT) messages idempotently.
     */
    public Future<FailoverResult> handleNodeFailure(String failedNodeId) {
        if (failedNodeId == null || failedNodeId.isBlank()) {
            return Future.succeededFuture(new FailoverResult(failedNodeId, 0, 0, 0));
        }

        log.warn("Node failure detected: {}", failedNodeId);

        // Remove from known nodes
        knownNodes.remove(failedNodeId);

        // Notify listeners
        notifyNodeLeft(failedNodeId);

        RedisAPI api = redis();
        if (api == null) {
            return Future.succeededFuture(new FailoverResult(failedNodeId, 0, 0, 0));
        }

        // Remove failed node from active nodes set and delete stale metrics key
        Future<Void> deregisterFuture = Future.all(
                api.srem(List.of(ACTIVE_NODES_KEY, failedNodeId))
                        .onSuccess(v -> log.debug("Removed failed node from active set: {}", failedNodeId))
                        .onFailure(err -> log.error("Failed to remove node from active set: {}", err.getMessage()))
                        .recover(err -> Future.succeededFuture()),
                api.del(List.of(NODE_METRICS_KEY_PREFIX + failedNodeId))
                        .recover(err -> Future.succeededFuture()))
                .mapEmpty();

        AtomicInteger cleanedConnections = new AtomicInteger(0);
        AtomicInteger publishedWills = new AtomicInteger(0);
        AtomicInteger skippedConnections = new AtomicInteger(0);

        return deregisterFuture
                .compose(v -> scanAndCleanupConnections(
                        api, failedNodeId, "0", cleanedConnections, publishedWills, skippedConnections))
                .map(v -> {
                    FailoverResult result = new FailoverResult(
                            failedNodeId,
                            cleanedConnections.get(),
                            publishedWills.get(),
                            skippedConnections.get());
                    log.info("Failover cleanup completed for node {}: cleanedConnections={}, publishedWills={}, skipped={}",
                            failedNodeId, result.cleanedConnections(), result.publishedWills(), result.skippedConnections());
                    return result;
                });
    }

    private Future<Void> scanAndCleanupConnections(
            RedisAPI api,
            String failedNodeId,
            String cursor,
            AtomicInteger cleanedConnections,
            AtomicInteger publishedWills,
            AtomicInteger skippedConnections) {
        return api.scan(List.of(
                        cursor,
                        "MATCH", RedisSessionManager.CONNECTION_KEY_PREFIX + "*",
                        "COUNT", String.valueOf(FAILOVER_SCAN_COUNT)))
                .compose(scanResponse -> {
                    if (scanResponse == null || scanResponse.size() < 2) {
                        return Future.succeededFuture();
                    }

                    String nextCursor = scanResponse.get(0).toString();
                    Response keysResponse = scanResponse.get(1);
                    List<String> batchKeys = new ArrayList<>();
                    if (keysResponse != null) {
                        for (int i = 0; i < keysResponse.size(); i++) {
                            Response item = keysResponse.get(i);
                            if (item != null) {
                                batchKeys.add(item.toString());
                            }
                        }
                    }

                    Future<Void> batchFuture = batchKeys.isEmpty()
                            ? Future.succeededFuture()
                            : processConnectionBatch(api, failedNodeId, batchKeys,
                                    cleanedConnections, publishedWills, skippedConnections);

                    return batchFuture.compose(v -> {
                        if ("0".equals(nextCursor)) {
                            return Future.succeededFuture();
                        }
                        return scanAndCleanupConnections(
                                api, failedNodeId, nextCursor,
                                cleanedConnections, publishedWills, skippedConnections);
                    });
                });
    }

    private Future<Void> processConnectionBatch(
            RedisAPI api,
            String failedNodeId,
            List<String> batchKeys,
            AtomicInteger cleanedConnections,
            AtomicInteger publishedWills,
            AtomicInteger skippedConnections) {
        return api.mget(batchKeys)
                .compose(valuesResponse -> {
                    if (valuesResponse == null) {
                        return Future.succeededFuture();
                    }

                    List<Future<Void>> claimFutures = new ArrayList<>();
                    int limit = Math.min(batchKeys.size(), valuesResponse.size());
                    for (int i = 0; i < limit; i++) {
                        Response valResp = valuesResponse.get(i);
                        if (valResp == null) {
                            continue;
                        }
                        String key = batchKeys.get(i);
                        if (!key.startsWith(RedisSessionManager.CONNECTION_KEY_PREFIX)) {
                            continue;
                        }
                        String rawValue = valResp.toString();
                        String ownerNodeId = RedisSessionManager.extractNodeId(rawValue);
                        if (!failedNodeId.equals(ownerNodeId)) {
                            skippedConnections.incrementAndGet();
                            continue;
                        }

                        String clientId = key.substring(RedisSessionManager.CONNECTION_KEY_PREFIX.length());
                        String expectedConnId = RedisSessionManager.extractConnectionId(rawValue);

                        claimFutures.add(claimAndDeliverWill(
                                api, failedNodeId, clientId, key, rawValue, expectedConnId,
                                cleanedConnections, publishedWills, skippedConnections));
                    }

                    if (claimFutures.isEmpty()) {
                        return Future.succeededFuture();
                    }
                    return Future.all(claimFutures).mapEmpty();
                });
    }

    private Future<Void> claimAndDeliverWill(
            RedisAPI api,
            String failedNodeId,
            String clientId,
            String connectionKey,
            String expectedRawValue,
            String expectedConnectionId,
            AtomicInteger cleanedConnections,
            AtomicInteger publishedWills,
            AtomicInteger skippedConnections) {
        String lwtKey = RedisSessionManager.LWT_KEY_PREFIX + clientId;
        return api.eval(List.of(
                        CLAIM_FAILED_CONNECTION_SCRIPT,
                        "3",
                        connectionKey,
                        RedisSessionManager.ACTIVE_CONNECTIONS_KEY,
                        lwtKey,
                        expectedRawValue,
                        clientId))
                .compose(evalResponse -> {
                    int claimed = (evalResponse != null && evalResponse.size() >= 1 && evalResponse.get(0) != null)
                            ? evalResponse.get(0).toInteger()
                            : 0;
                    if (claimed <= 0) {
                        // Either already claimed by another surviving node or client reconnected elsewhere
                        skippedConnections.incrementAndGet();
                        return Future.succeededFuture();
                    }

                    cleanedConnections.incrementAndGet();
                    MetricsVerticle.incrementFailoverConnectionsCleaned();
                    log.info("Cleaned up stale connection for client {} from failed node {} (connectionId={})",
                            clientId, failedNodeId, expectedConnectionId);

                    String lwtJson = (evalResponse.size() >= 2 && evalResponse.get(1) != null)
                            ? evalResponse.get(1).toString()
                            : "";
                    if (!lwtJson.isEmpty()) {
                        return publishWillFromJson(clientId, expectedConnectionId, lwtJson, publishedWills);
                    }

                    // Fallback: check session record if LWT was only persisted in ClientSession
                    return publishFallbackWillFromSession(
                            api, failedNodeId, clientId, expectedConnectionId, publishedWills);
                })
                .recover(err -> {
                    log.error("Failed to claim/cleanup connection for client {} on failed node {}: {}",
                            clientId, failedNodeId, err.getMessage());
                    return Future.succeededFuture();
                });
    }

    private Future<Void> publishWillFromJson(
            String clientId,
            String expectedConnectionId,
            String lwtJson,
            AtomicInteger publishedWills) {
        try {
            JsonObject lwt = new JsonObject(lwtJson);
            String lwtConnectionId = lwt.getString("connectionId");
            if (expectedConnectionId != null && lwtConnectionId != null
                    && !expectedConnectionId.equals(lwtConnectionId)) {
                log.debug("Skipping LWT for {} due to connectionId mismatch (expected={}, actual={})",
                        clientId, expectedConnectionId, lwtConnectionId);
                return Future.succeededFuture();
            }

            String topic = lwt.getString("topic");
            if (topic == null || topic.isEmpty()) {
                log.warn("Ignoring failover LWT with empty topic for client {}", clientId);
                return Future.succeededFuture();
            }

            byte[] payloadBytes = lwt.getBinary("payload");
            int rawQos = lwt.getInteger("qos", 0);
            int safeQos = (rawQos >= 0 && rawQos <= 2) ? rawQos : 0;
            boolean retain = lwt.getBoolean("retain", false);

            return publishFailoverWill(clientId, topic, payloadBytes, safeQos, retain, publishedWills);
        } catch (Exception e) {
            log.error("Failed to parse persisted LWT JSON for client {}: {}", clientId, e.getMessage());
            return Future.succeededFuture();
        }
    }

    private Future<Void> publishFallbackWillFromSession(
            RedisAPI api,
            String failedNodeId,
            String clientId,
            String expectedConnectionId,
            AtomicInteger publishedWills) {
        String sessionKey = RedisSessionManager.SESSION_KEY_PREFIX + clientId;
        return api.get(sessionKey)
                .compose(resp -> {
                    if (resp == null) {
                        return Future.succeededFuture();
                    }
                    try {
                        JsonObject sessionJson = new JsonObject(resp.toString());
                        String sessionNodeId = sessionJson.getString("nodeId");
                        if (!failedNodeId.equals(sessionNodeId)) {
                            return Future.succeededFuture();
                        }
                        String sessionConnId = sessionJson.getString("connectionId");
                        if (expectedConnectionId != null && sessionConnId != null
                                && !expectedConnectionId.equals(sessionConnId)) {
                            return Future.succeededFuture();
                        }
                        JsonObject willObj = sessionJson.getJsonObject("willMessage");
                        if (willObj == null) {
                            return Future.succeededFuture();
                        }
                        String topic = willObj.getString("topic");
                        if (topic == null || topic.isEmpty()) {
                            return Future.succeededFuture();
                        }
                        byte[] payloadBytes = willObj.getBinary("payload");
                        int rawQos = willObj.getInteger("qos", 0);
                        int safeQos = (rawQos >= 0 && rawQos <= 2) ? rawQos : 0;
                        boolean retain = willObj.getBoolean("retain", false);

                        // Clear willMessage in persisted session to avoid stale LWT on future inspection
                        sessionJson.putNull("willMessage");
                        int expiry = config.getSessionExpiry() > 0 ? config.getSessionExpiry() : 86400;
                        Future<Void> updateSessionFuture = api.setex(
                                        sessionKey, String.valueOf(expiry), sessionJson.encode())
                                .recover(err -> Future.succeededFuture())
                                .mapEmpty();

                        return updateSessionFuture.compose(v ->
                                publishFailoverWill(clientId, topic, payloadBytes, safeQos, retain, publishedWills));
                    } catch (Exception e) {
                        log.warn("Failed to inspect fallback session LWT for {}: {}", clientId, e.getMessage());
                        return Future.succeededFuture();
                    }
                })
                .recover(err -> {
                    log.warn("Failed to read session fallback LWT for {}: {}", clientId, err.getMessage());
                    return Future.succeededFuture();
                });
    }

    private Future<Void> publishFailoverWill(
            String clientId,
            String topic,
            byte[] payloadBytes,
            int qos,
            boolean retain,
            AtomicInteger publishedWills) {
        byte[] safeBytes = payloadBytes != null ? payloadBytes : new byte[0];
        log.info("Publishing failover Will message for {}: topic={}, qos={}, retain={}",
                clientId, topic, qos, retain);

        if (willMessagePublisher != null) {
            return willMessagePublisher.publish(clientId, topic, Buffer.buffer(safeBytes), MqttQoS.valueOf(qos), retain)
                    .onSuccess(v -> {
                        publishedWills.incrementAndGet();
                        MetricsVerticle.incrementFailoverLwtPublished();
                    })
                    .onFailure(err -> log.error("Failed to publish failover Will message for {}: {}",
                            clientId, err.getMessage()))
                    .recover(err -> Future.succeededFuture());
        }

        // Fallback to Event Bus if no WillMessagePublisher is wired
        vertx.eventBus().publish("mqtt.will.publish", new JsonObject()
                .put("clientId", clientId)
                .put("topic", topic)
                .put("payload", safeBytes)
                .put("qos", qos)
                .put("retain", retain));
        publishedWills.incrementAndGet();
        MetricsVerticle.incrementFailoverLwtPublished();
        return Future.succeededFuture();
    }

    /**
     * Get list of active nodes
     */
    public Future<Set<String>> getActiveNodes() {
        RedisAPI api = redis();
        if (api == null) {
            return Future.failedFuture("Redis client not connected");
        }
        return api.smembers(ACTIVE_NODES_KEY)
                .map(response -> {
                    Set<String> nodes = new HashSet<>();
                    if (response != null) {
                        for (int i = 0; i < response.size(); i++) {
                            nodes.add(response.get(i).toString());
                        }
                    }
                    return nodes;
                });
    }

    /**
     * Check if a specific node is alive
     */
    public Future<Boolean> isNodeAlive(String targetNodeId) {
        RedisAPI api = redis();
        if (api == null) {
            return Future.failedFuture("Redis client not connected");
        }
        String nodeKey = NODE_HEARTBEAT_KEY_PREFIX + targetNodeId;
        return api.exists(List.of(nodeKey))
                .map(response -> response != null && response.toInteger() > 0);
    }

    /**
     * Add a node event listener
     */
    public void addListener(NodeEventListener listener) {
        listeners.add(listener);
    }

    /**
     * Remove a node event listener
     */
    public void removeListener(NodeEventListener listener) {
        listeners.remove(listener);
    }

    private void notifyNodeJoined(String nodeId) {
        for (NodeEventListener listener : listeners) {
            try {
                listener.onNodeJoined(nodeId);
            } catch (Exception e) {
                log.error("Error notifying listener of node join", e);
            }
        }
    }

    private void notifyNodeLeft(String nodeId) {
        for (NodeEventListener listener : listeners) {
            try {
                listener.onNodeLeft(nodeId);
            } catch (Exception e) {
                log.error("Error notifying listener of node leave", e);
            }
        }
    }

    /**
     * Get the current node ID
     */
    public String getNodeId() {
        return nodeId;
    }

    SessionManager getSessionManager() {
        return sessionManager;
    }

    /**
     * Functional interface for publishing failover Last Will messages through the broker pipeline.
     */
    @FunctionalInterface
    public interface WillMessagePublisher {
        Future<Void> publish(String clientId, String topic, Buffer payload, MqttQoS qos, boolean retain);
    }

    /**
     * Summary of a node failover cleanup pass.
     */
    public record FailoverResult(
            String failedNodeId,
            int cleanedConnections,
            int publishedWills,
            int skippedConnections) {
    }

    /**
     * Interface for node event listeners
     */
    public interface NodeEventListener {
        void onNodeJoined(String nodeId);

        void onNodeLeft(String nodeId);
    }
}
