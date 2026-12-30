package org.dynabot.session;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.redis.client.*;
import lombok.extern.slf4j.Slf4j;
import org.dynabot.config.AppConfig;
import org.dynabot.util.JsonUtils;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Redis-based distributed session manager.
 * Stores session data in Redis for cluster-wide access.
 */
@Slf4j
public class RedisSessionManager implements SessionManager {

    static final String SESSION_KEY_PREFIX = "dynamq:session:";
    static final String CONNECTION_KEY_PREFIX = "dynamq:connection:";
    private static final String SUBSCRIPTION_KEY_PREFIX = "dynamq:subscriptions:";
    private static final String OFFLINE_KEY_PREFIX = "dynamq:offline:";
    private static final String SESSION_COUNT_KEY = "dynamq:session:count";
    private static final String KICK_CHANNEL = "dynamq:cluster:kick";

    static final String COMPARE_AND_DELETE_SCRIPT =
            "if redis.call('get', KEYS[1]) == ARGV[1] then " +
            "    return redis.call('del', KEYS[1]) " +
            "else " +
            "    return 0 " +
            "end";

    static final String COMPARE_AND_EXPIRE_SCRIPT =
            "if redis.call('get', KEYS[1]) == ARGV[1] then " +
            "    return redis.call('expire', KEYS[1], tonumber(ARGV[2])) " +
            "else " +
            "    return 0 " +
            "end";

    private static final long MAX_REFRESH_THROTTLE_MS = 30_000L;
    private static final long MIN_REFRESH_THROTTLE_MS = 250L;
    private static final int MIN_CLEAN_SESSION_TTL_SECONDS = 60;

    private final Vertx vertx;
    private final AppConfig config;
    private final RedisAPI redis;
    private final ObjectMapper objectMapper;

    // Local cache for frequently accessed sessions
    private final ConcurrentHashMap<String, ClientSession> localCache = new ConcurrentHashMap<>();

    public RedisSessionManager(Vertx vertx, AppConfig config) {
        this.vertx = vertx;
        this.config = config;

        // Use shared ObjectMapper from JsonUtils
        this.objectMapper = JsonUtils.getMapper();

        // Create Redis client
        RedisOptions options = new RedisOptions()
                .setConnectionString(config.getRedisConnectionString())
                .setMaxPoolSize(config.getRedisMaxPoolSize())
                .setMaxWaitingHandlers(config.getRedisMaxWaitingHandlers());

        Redis client = Redis.createClient(vertx, options);
        this.redis = RedisAPI.api(client);

        log.info("Redis session manager initialized: {}", config.getRedisConnectionString());
    }

    /**
     * Package-private constructor for testing with an injected RedisAPI.
     */
    RedisSessionManager(Vertx vertx, AppConfig config, RedisAPI redis) {
        this.vertx = vertx;
        this.config = config;
        this.objectMapper = JsonUtils.getMapper();
        this.redis = redis;
    }

    static String formatConnectionValue(String nodeId, String connectionId) {
        return nodeId + ":" + connectionId;
    }

    static String extractNodeId(String connectionValue) {
        if (connectionValue == null) {
            return null;
        }
        int idx = connectionValue.lastIndexOf(':');
        return idx > 0 ? connectionValue.substring(0, idx) : connectionValue;
    }

    static String extractConnectionId(String connectionValue) {
        if (connectionValue == null) {
            return null;
        }
        int idx = connectionValue.lastIndexOf(':');
        return idx > 0 && idx < connectionValue.length() - 1 ? connectionValue.substring(idx + 1) : null;
    }

    int getConnectionTtlSeconds() {
        return Math.max(config.getKeepAliveMax() * 2, 1);
    }

    int getSessionTtlSeconds(boolean cleanSession) {
        if (cleanSession) {
            return Math.max(config.getKeepAliveMax() * 2, MIN_CLEAN_SESSION_TTL_SECONDS);
        }
        return config.getSessionExpiry() > 0 ? config.getSessionExpiry() : 86400;
    }

    long getRefreshThrottleMillis() {
        int ttlSeconds = getConnectionTtlSeconds();
        long quarterTtlMs = (ttlSeconds * 1000L) / 4L;
        return Math.min(MAX_REFRESH_THROTTLE_MS, Math.max(MIN_REFRESH_THROTTLE_MS, quarterTtlMs));
    }

    @Override
    public Future<ClientSession> createSession(String clientId, boolean cleanSession) {
        String sessionKey = SESSION_KEY_PREFIX + clientId;
        String connectionKey = CONNECTION_KEY_PREFIX + clientId;
        String subscriptionKey = SUBSCRIPTION_KEY_PREFIX + clientId;
        String offlineKey = OFFLINE_KEY_PREFIX + clientId;

        if (cleanSession) {
            // Clean session: delete existing session, connection, subscriptions, and offline queue
            return redis.del(List.of(sessionKey, connectionKey, subscriptionKey, offlineKey))
                    .compose(v -> createNewSession(clientId, true));
        } else {
            // Try to restore existing session
            return redis.get(sessionKey)
                    .compose(response -> {
                        if (response != null) {
                            try {
                                ClientSession session = objectMapper.readValue(
                                        response.toString(), ClientSession.class);
                                session.setCleanSession(false);
                                session.setRestored(true);
                                session.setConnectionId(UUID.randomUUID().toString());
                                session.setNodeId(config.getNodeName());
                                session.setConnectedAt(Instant.now());
                                session.touch();
                                return saveSession(session, true)
                                        .map(v -> {
                                            localCache.put(clientId, session);
                                            log.debug("Restored session from Redis for: {} (connectionId={})",
                                                    clientId, session.getConnectionId());
                                            return session;
                                        });
                            } catch (Exception e) {
                                log.warn("Failed to deserialize session, creating new: {}", clientId, e);
                                return createNewSession(clientId, false);
                            }
                        } else {
                            return createNewSession(clientId, false);
                        }
                    });
        }
    }

    private Future<ClientSession> createNewSession(String clientId, boolean cleanSession) {
        ClientSession session = ClientSession.builder()
                .clientId(clientId)
                .cleanSession(cleanSession)
                .connectionId(UUID.randomUUID().toString())
                .connectedAt(Instant.now())
                .lastActivityAt(Instant.now())
                .nodeId(config.getNodeName())
                .subscriptions(new ConcurrentHashMap<>())
                .pendingQoS1(new ConcurrentHashMap<>())
                .pendingQoS2(new ConcurrentHashMap<>())
                .build();

        return saveSession(session, true)
                .compose(v -> {
                    // Increment session count
                    return redis.incr(SESSION_COUNT_KEY).map(r -> {
                        localCache.put(clientId, session);
                        log.debug("Created new session in Redis for: {} (connectionId={})",
                                clientId, session.getConnectionId());
                        return session;
                    });
                });
    }

    private Future<Void> saveSession(ClientSession session, boolean writeConnectionKey) {
        String sessionKey = SESSION_KEY_PREFIX + session.getClientId();
        String connectionKey = CONNECTION_KEY_PREFIX + session.getClientId();

        if (session.getConnectionId() == null || session.getConnectionId().isEmpty()) {
            session.setConnectionId(UUID.randomUUID().toString());
        }
        if (session.getNodeId() == null || session.getNodeId().isEmpty()) {
            session.setNodeId(config.getNodeName());
        }

        try {
            String sessionJson = objectMapper.writeValueAsString(session);

            // Clean sessions get a bounded safety TTL; persistent sessions use sessionExpiry
            int expiry = getSessionTtlSeconds(session.isCleanSession());
            Future<Response> sessionFuture = redis.setex(sessionKey, String.valueOf(expiry), sessionJson);

            if (!writeConnectionKey) {
                return sessionFuture.mapEmpty();
            }

            // Save connection mapping (<nodeId>:<connectionId>) with bounded keep-alive TTL
            String connectionValue = formatConnectionValue(session.getNodeId(), session.getConnectionId());
            int connectionTtl = getConnectionTtlSeconds();
            session.setLastConnectionRefreshMillis(System.currentTimeMillis());

            Future<Response> connectionFuture = redis.setex(
                    connectionKey,
                    String.valueOf(connectionTtl),
                    connectionValue);

            return Future.all(sessionFuture, connectionFuture).mapEmpty();
        } catch (Exception e) {
            return Future.failedFuture(e);
        }
    }

    @Override
    public Future<Optional<ClientSession>> getSession(String clientId) {
        // Check local cache first
        ClientSession cached = localCache.get(clientId);
        if (cached != null) {
            return Future.succeededFuture(Optional.of(cached));
        }

        // Fetch from Redis
        String sessionKey = SESSION_KEY_PREFIX + clientId;
        return redis.get(sessionKey)
                .map(response -> {
                    if (response != null) {
                        try {
                            ClientSession session = objectMapper.readValue(
                                    response.toString(), ClientSession.class);
                            localCache.put(clientId, session);
                            return Optional.of(session);
                        } catch (Exception e) {
                            log.warn("Failed to deserialize session: {}", clientId, e);
                            return Optional.<ClientSession>empty();
                        }
                    }
                    return Optional.<ClientSession>empty();
                });
    }

    @Override
    public Future<Void> updateSession(ClientSession session) {
        localCache.put(session.getClientId(), session);
        return saveSession(session, true);
    }

    @Override
    public Future<Void> disconnectSession(ClientSession session) {
        String clientId = session.getClientId();
        session.setEndpoint(null);
        localCache.remove(clientId, session);

        if (session.isCleanSession()) {
            return removeSession(clientId, true);
        }

        // Persistent disconnect: persist session state WITHOUT re-writing connection key,
        // and delete the active connection key only if it still matches this epoch.
        Future<Void> saveFuture = saveSession(session, false);
        Future<Void> releaseFuture = releaseConnection(clientId, session.getConnectionId());
        return Future.all(saveFuture, releaseFuture).mapEmpty();
    }

    @Override
    public Future<Void> releaseConnection(String clientId, String connectionId) {
        if (clientId == null || connectionId == null || connectionId.isEmpty()) {
            return Future.succeededFuture();
        }
        String connectionKey = CONNECTION_KEY_PREFIX + clientId;
        String expectedValue = formatConnectionValue(config.getNodeName(), connectionId);
        return compareAndDeleteConnection(connectionKey, expectedValue);
    }

    private Future<Void> compareAndDeleteConnection(String connectionKey, String expectedValue) {
        return redis.eval(List.of(COMPARE_AND_DELETE_SCRIPT, "1", connectionKey, expectedValue))
                .onFailure(err -> log.warn("Failed compare-and-delete on {}: {}", connectionKey, err.getMessage()))
                .mapEmpty();
    }

    @Override
    public Future<Void> refreshConnectionTtl(ClientSession session) {
        if (session == null || session.getClientId() == null || session.getConnectionId() == null) {
            return Future.succeededFuture();
        }

        long now = System.currentTimeMillis();
        long throttleMs = getRefreshThrottleMillis();
        if (now - session.getLastConnectionRefreshMillis() < throttleMs) {
            return Future.succeededFuture();
        }
        session.setLastConnectionRefreshMillis(now);

        String connectionKey = CONNECTION_KEY_PREFIX + session.getClientId();
        String nodeId = session.getNodeId() != null ? session.getNodeId() : config.getNodeName();
        String expectedValue = formatConnectionValue(nodeId, session.getConnectionId());
        int ttlSeconds = getConnectionTtlSeconds();

        return redis.eval(List.of(
                        COMPARE_AND_EXPIRE_SCRIPT,
                        "1",
                        connectionKey,
                        expectedValue,
                        String.valueOf(ttlSeconds)))
                .onFailure(err -> log.debug("Failed to refresh connection TTL for {}: {}",
                        session.getClientId(), err.getMessage()))
                .mapEmpty();
    }

    @Override
    public Future<Void> removeSession(String clientId, boolean permanent) {
        localCache.remove(clientId);

        String connectionKey = CONNECTION_KEY_PREFIX + clientId;

        if (permanent) {
            String sessionKey = SESSION_KEY_PREFIX + clientId;
            return redis.del(List.of(sessionKey, connectionKey))
                    .compose(deleted -> {
                        // Decrement session count if session was actually deleted
                        if (deleted != null && deleted.toInteger() > 0) {
                            return redis.decr(SESSION_COUNT_KEY).mapEmpty();
                        }
                        return Future.succeededFuture();
                    });
        } else {
            return redis.del(List.of(connectionKey)).mapEmpty();
        }
    }

    @Override
    public Future<Boolean> isClientConnected(String clientId) {
        String connectionKey = CONNECTION_KEY_PREFIX + clientId;
        return redis.exists(List.of(connectionKey))
                .map(response -> response != null && response.toInteger() > 0);
    }

    @Override
    public Future<Optional<String>> getClientNode(String clientId) {
        String connectionKey = CONNECTION_KEY_PREFIX + clientId;
        return redis.get(connectionKey)
                .map(response -> {
                    if (response != null) {
                        return Optional.ofNullable(extractNodeId(response.toString()));
                    }
                    return Optional.<String>empty();
                });
    }

    @Override
    public Future<Void> forceDisconnect(String clientId) {
        String connectionKey = CONNECTION_KEY_PREFIX + clientId;
        return redis.get(connectionKey)
                .compose(response -> {
                    if (response == null) {
                        log.debug("Client {} not connected, nothing to disconnect", clientId);
                        return Future.succeededFuture();
                    }

                    String rawValue = response.toString();
                    String targetNode = extractNodeId(rawValue);
                    String supersededConnectionId = extractConnectionId(rawValue);
                    String currentNode = config.getNodeName();

                    JsonObject kickCommand = new JsonObject()
                            .put("action", "kick")
                            .put("clientId", clientId)
                            .put("connectionId", supersededConnectionId)
                            .put("targetNode", targetNode)
                            .put("sourceNode", currentNode);

                    if (currentNode.equals(targetNode)) {
                        // Client is on this node, disconnect locally with superseded epoch
                        log.debug("Client {} is on this node (connectionId={}), disconnecting locally",
                                clientId, supersededConnectionId);
                        vertx.eventBus().publish("mqtt.disconnect." + clientId, kickCommand);
                        return compareAndDeleteConnection(connectionKey, rawValue);
                    } else {
                        // Client is on another node, use Redis PubSub to notify that node
                        log.info("Client {} is on node {} (connectionId={}), sending cluster kick command",
                                clientId, targetNode, supersededConnectionId);
                        return redis.publish(KICK_CHANNEL, kickCommand.encode())
                                .compose(v -> compareAndDeleteConnection(connectionKey, rawValue));
                    }
                });
    }

    /**
     * Subscribe to kick commands from other nodes
     */
    public void subscribeToKickCommands() {
        String nodeName = config.getNodeName();

        // Create a separate Redis connection for PubSub
        RedisOptions options = new RedisOptions()
                .setConnectionString(config.getRedisConnectionString());

        Redis.createClient(vertx, options).connect()
                .onSuccess(conn -> {
                    conn.handler(message -> {
                        if (message != null && message.size() >= 3) {
                            String type = message.get(0).toString();

                            // Only process actual messages, not subscription confirmations
                            if (!"message".equals(type)) {
                                return;
                            }

                            String channel = message.get(1).toString();
                            String payload = message.get(2).toString();

                            if (KICK_CHANNEL.equals(channel)) {
                                try {
                                    JsonObject cmd = new JsonObject(payload);
                                    String targetNode = cmd.getString("targetNode");
                                    String clientId = cmd.getString("clientId");
                                    String connectionId = cmd.getString("connectionId");

                                    // Only process if this command is for this node
                                    if (nodeName.equals(targetNode)) {
                                        log.info("Received kick command for client {} (connectionId={}) from node {}",
                                                clientId, connectionId, cmd.getString("sourceNode"));
                                        // Trigger local disconnect with epoch info
                                        vertx.eventBus().publish("mqtt.disconnect." + clientId, cmd);
                                        // Guard local cache removal by connectionId epoch
                                        localCache.computeIfPresent(clientId, (k, existing) ->
                                                (connectionId == null || connectionId.equals(existing.getConnectionId()))
                                                        ? null : existing);
                                    }
                                } catch (Exception e) {
                                    log.warn("Failed to process kick command: {}", e.getMessage());
                                }
                            }
                        }
                    });

                    // Subscribe to kick channel
                    conn.send(Request.cmd(Command.SUBSCRIBE).arg(KICK_CHANNEL))
                            .onSuccess(v -> log.info("Subscribed to kick channel: {}", KICK_CHANNEL))
                            .onFailure(err -> log.error("Failed to subscribe to kick channel", err));
                })
                .onFailure(err -> log.error("Failed to connect to Redis for kick subscription", err));
    }

    @Override
    public Future<Long> getSessionCount() {
        // Use dedicated counter instead of KEYS command for O(1) performance
        return redis.get(SESSION_COUNT_KEY)
                .map(response -> {
                    if (response != null) {
                        try {
                            return Long.parseLong(response.toString());
                        } catch (NumberFormatException e) {
                            return 0L;
                        }
                    }
                    return 0L;
                });
    }
}
