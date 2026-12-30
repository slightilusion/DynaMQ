package org.dynabot.session;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.mqtt.MqttEndpoint;
import io.vertx.redis.client.*;
import lombok.extern.slf4j.Slf4j;
import org.dynabot.config.AppConfig;
import org.dynabot.util.JsonUtils;

import java.net.URI;
import java.net.URISyntaxException;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Redis-based distributed session manager.
 * Stores session data in Redis for cluster-wide access.
 */
@Slf4j
public class RedisSessionManager implements SessionManager {

    private static final String SESSION_KEY_PREFIX = "dynamq:session:";
    private static final String CONNECTION_KEY_PREFIX = "dynamq:connection:";
    private static final String INFLIGHT_QOS1_KEY_PREFIX = "dynamq:inflight:qos1:";
    private static final String INFLIGHT_QOS2_KEY_PREFIX = "dynamq:inflight:qos2:";
    private static final String INBOUND_QOS2_KEY_PREFIX = "dynamq:inbound:qos2:";
    private static final String QUEUE_KEY_PREFIX = "dynamq:queue:";
    private static final String SESSION_COUNT_KEY = "dynamq:session:count";
    private static final String KICK_CHANNEL = "dynamq:cluster:kick";

    private static final Pattern FALLBACK_REDIS_URI_PATTERN = Pattern
            .compile("^(rediss?)://(?:.*@)?(\\[[^\\]]+\\]|[^:/?#\\s@]+)(?::(\\d+))?(?:[/?#].*)?$");

    private final Vertx vertx;
    private final AppConfig config;
    private final RedisAPI redis;
    private final ObjectMapper objectMapper;

    // Local cache for frequently accessed sessions
    private final ConcurrentHashMap<String, ClientSession> localCache = new ConcurrentHashMap<>();
    private final AtomicBoolean kickSubscribed = new AtomicBoolean(false);
    private volatile RedisConnection kickPubSubConnection;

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

        log.info("Redis session manager initialized: {}", sanitizeRedisUri(config.getRedisConnectionString()));
    }

    /**
     * Sanitize a Redis connection URI for logging by stripping userinfo credentials,
     * paths, query parameters, and fragments, keeping only scheme, host, and port.
     */
    public static String sanitizeRedisUri(String connectionString) {
        if (connectionString == null || connectionString.isBlank()) {
            return "<unconfigured>";
        }

        String trimmed = connectionString.trim();
        try {
            URI uri = new URI(trimmed);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme != null && !scheme.isBlank() && host != null && !host.isBlank()) {
                int port = uri.getPort();
                return port != -1 ? scheme + "://" + host + ":" + port : scheme + "://" + host;
            }
        } catch (URISyntaxException ignored) {
            // Fall through to safe regex fallback below
        }

        Matcher matcher = FALLBACK_REDIS_URI_PATTERN.matcher(trimmed);
        if (matcher.matches()) {
            String scheme = matcher.group(1);
            String host = matcher.group(2);
            String port = matcher.group(3);
            return port != null ? scheme + "://" + host + ":" + port : scheme + "://" + host;
        }

        return "<redacted>";
    }

    /**
     * Constructor with injected RedisAPI (for testing or custom Redis clients).
     */
    public RedisSessionManager(Vertx vertx, AppConfig config, RedisAPI redis) {
        this.vertx = vertx;
        this.config = config;
        this.objectMapper = JsonUtils.getMapper();
        this.redis = redis;
    }

    @Override
    public Future<ClientSession> createSession(String clientId, boolean cleanSession) {
        String sessionKey = SESSION_KEY_PREFIX + clientId;

        if (cleanSession) {
            // Clean session: delete existing session and all inflight/inbound/queue keys
            return redis.del(allClientKeys(clientId))
                    .compose(v -> createNewSession(clientId, cleanSession));
        } else {
            // Try to restore existing session along with inflight QoS 1/2, inbound QoS 2, and queue
            return redis.get(sessionKey)
                    .compose(response -> {
                        if (response != null) {
                            try {
                                ClientSession session = objectMapper.readValue(
                                        response.toString(), ClientSession.class);
                                session.ensureInitialized();
                                session.setRestored(true);
                                session.setConnectedAt(Instant.now());
                                session.touch();
                                return restoreInflightState(session)
                                        .map(restoredSession -> {
                                            localCache.put(clientId, restoredSession);
                                            log.debug("Restored session from Redis for: {} (qos1={}, qos2={}, inboundQos2={}, queue={})",
                                                    clientId,
                                                    restoredSession.getPendingQoS1().size(),
                                                    restoredSession.getPendingQoS2().size(),
                                                    restoredSession.getInboundQoS2().size(),
                                                    restoredSession.getPendingQueue().size());
                                            return restoredSession;
                                        });
                            } catch (Exception e) {
                                log.warn("Failed to deserialize session, creating new: {}", clientId, e);
                                return createNewSession(clientId, cleanSession);
                            }
                        } else {
                            return createNewSession(clientId, cleanSession);
                        }
                    });
        }
    }

    private Future<ClientSession> restoreInflightState(ClientSession session) {
        String clientId = session.getClientId();
        Future<Response> qos1Future = redis.hgetall(INFLIGHT_QOS1_KEY_PREFIX + clientId);
        Future<Response> qos2Future = redis.hgetall(INFLIGHT_QOS2_KEY_PREFIX + clientId);
        Future<Response> inboundFuture = redis.smembers(INBOUND_QOS2_KEY_PREFIX + clientId);
        Future<Response> queueFuture = redis.get(QUEUE_KEY_PREFIX + clientId);

        return Future.all(qos1Future, qos2Future, inboundFuture, queueFuture)
                .map(cf -> {
                    session.getPendingQoS1().clear();
                    session.getPendingQoS2().clear();
                    session.getInboundQoS2().clear();
                    session.getPendingQueue().clear();

                    populatePendingMap(qos1Future.result(), session.getPendingQoS1());
                    populatePendingMap(qos2Future.result(), session.getPendingQoS2());
                    populateInboundSet(inboundFuture.result(), session.getInboundQoS2());
                    populateQueue(queueFuture.result(), session.getPendingQueue());

                    // Ensure sequence counter is ahead of any restored pending/queued sequence
                    long maxSeq = session.getSequenceCounter().get();
                    for (ClientSession.PendingMessage pm : session.getPendingQoS1().values()) {
                        maxSeq = Math.max(maxSeq, pm.getSequence());
                    }
                    for (ClientSession.PendingMessage pm : session.getPendingQoS2().values()) {
                        maxSeq = Math.max(maxSeq, pm.getSequence());
                    }
                    for (ClientSession.QueuedMessage qm : session.getPendingQueue()) {
                        maxSeq = Math.max(maxSeq, qm.getSequence());
                    }
                    session.getSequenceCounter().set(maxSeq);

                    return session;
                });
    }

    private void populatePendingMap(Response response, ConcurrentHashMap<Integer, ClientSession.PendingMessage> target) {
        if (response == null || response.size() == 0) {
            return;
        }
        if (response.type() == ResponseType.MULTI) {
            Set<String> keys = response.getKeys();
            if (keys != null && !keys.isEmpty()) {
                for (String key : keys) {
                    Response val = response.get(key);
                    if (val != null) {
                        parseAndPutPending(val.toString(), target);
                    }
                }
            } else {
                for (int i = 0; i + 1 < response.size(); i += 2) {
                    Response val = response.get(i + 1);
                    if (val != null) {
                        parseAndPutPending(val.toString(), target);
                    }
                }
            }
        }
    }

    private void parseAndPutPending(String json, ConcurrentHashMap<Integer, ClientSession.PendingMessage> target) {
        try {
            ClientSession.PendingMessage pending = objectMapper.readValue(json, ClientSession.PendingMessage.class);
            if (pending != null && pending.getMessageId() > 0) {
                target.put(pending.getMessageId(), pending);
            }
        } catch (Exception e) {
            log.warn("Failed to deserialize pending message from Redis: {}", e.getMessage());
        }
    }

    private void populateInboundSet(Response response, Set<Integer> target) {
        if (response == null) {
            return;
        }
        for (Response item : response) {
            if (item != null) {
                try {
                    target.add(Integer.parseInt(item.toString()));
                } catch (NumberFormatException e) {
                    log.warn("Invalid inbound QoS 2 packet ID in Redis: {}", item);
                }
            }
        }
    }

    private void populateQueue(Response response, java.util.Queue<ClientSession.QueuedMessage> target) {
        if (response == null) {
            return;
        }
        try {
            List<ClientSession.QueuedMessage> queued = objectMapper.readValue(
                    response.toString(), new TypeReference<List<ClientSession.QueuedMessage>>() {});
            if (queued != null) {
                target.addAll(queued);
            }
        } catch (Exception e) {
            log.warn("Failed to deserialize queued messages from Redis: {}", e.getMessage());
        }
    }

    private List<String> allClientKeys(String clientId) {
        return List.of(
                SESSION_KEY_PREFIX + clientId,
                CONNECTION_KEY_PREFIX + clientId,
                INFLIGHT_QOS1_KEY_PREFIX + clientId,
                INFLIGHT_QOS2_KEY_PREFIX + clientId,
                INBOUND_QOS2_KEY_PREFIX + clientId,
                QUEUE_KEY_PREFIX + clientId);
    }

    private Future<ClientSession> createNewSession(String clientId, boolean cleanSession) {
        ClientSession session = ClientSession.builder()
                .clientId(clientId)
                .cleanSession(cleanSession)
                .restored(false)
                .connectedAt(Instant.now())
                .lastActivityAt(Instant.now())
                .nodeId(config.getNodeName())
                .subscriptions(new ConcurrentHashMap<>())
                .pendingQoS1(new ConcurrentHashMap<>())
                .pendingQoS2(new ConcurrentHashMap<>())
                .build();

        return saveSession(session)
                .compose(v -> {
                    // Increment session count
                    return redis.incr(SESSION_COUNT_KEY).map(r -> {
                        localCache.put(clientId, session);
                        log.debug("Created new session in Redis for: {}", clientId);
                        return session;
                    });
                });
    }

    private Future<Void> saveSession(ClientSession session) {
        String sessionKey = SESSION_KEY_PREFIX + session.getClientId();
        String connectionKey = CONNECTION_KEY_PREFIX + session.getClientId();

        try {
            String sessionJson = objectMapper.writeValueAsString(session);

            // Save session data (with expiry for persistent sessions)
            int expiry = session.isCleanSession() ? 0 : config.getSessionExpiry();

            Future<Response> sessionFuture;
            if (expiry > 0) {
                sessionFuture = redis.setex(sessionKey, String.valueOf(expiry), sessionJson);
            } else {
                sessionFuture = redis.set(List.of(sessionKey, sessionJson));
            }

            // Save or clear connection mapping based on current connection state
            Future<Response> connectionFuture;
            if (session.isConnected()) {
                connectionFuture = redis.setex(
                        connectionKey,
                        String.valueOf(config.getKeepAliveMax() * 2),
                        config.getNodeName());
            } else {
                connectionFuture = redis.del(List.of(connectionKey));
            }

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
        return saveSession(session);
    }

    @Override
    public Future<Void> removeSession(String clientId, boolean permanent) {
        localCache.remove(clientId);

        String connectionKey = CONNECTION_KEY_PREFIX + clientId;

        if (permanent) {
            return redis.del(allClientKeys(clientId))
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
        return redis.exists(java.util.List.of(connectionKey))
                .map(response -> response != null && response.toInteger() > 0);
    }

    @Override
    public Future<Optional<String>> getClientNode(String clientId) {
        String connectionKey = CONNECTION_KEY_PREFIX + clientId;
        return redis.get(connectionKey)
                .map(response -> {
                    if (response != null) {
                        return Optional.of(response.toString());
                    }
                    return Optional.<String>empty();
                });
    }

    @Override
    public Future<Void> forceDisconnect(String clientId) {
        // First check which node has this client
        return getClientNode(clientId)
                .compose(optNode -> {
                    if (optNode.isEmpty()) {
                        log.debug("Client {} not connected, nothing to disconnect", clientId);
                        return Future.succeededFuture();
                    }

                    String targetNode = optNode.get();
                    String currentNode = config.getNodeName();

                    if (currentNode.equals(targetNode)) {
                        // Client is on this node, disconnect locally on owning event loop context
                        log.debug("Client {} is on this node, disconnecting locally", clientId);
                        ClientSession existing = localCache.get(clientId);
                        Future<Void> closeFuture;
                        if (existing != null && existing.getEndpoint() != null) {
                            Promise<Void> promise = Promise.promise();
                            existing.runOnContext(() -> {
                                try {
                                    MqttEndpoint ep = existing.getEndpoint();
                                    if (ep != null && ep.isConnected()) {
                                        ep.close();
                                    }
                                } catch (Exception e) {
                                    log.warn("Error closing endpoint for {}", clientId, e);
                                } finally {
                                    promise.tryComplete();
                                }
                            });
                            closeFuture = promise.future();
                        } else {
                            vertx.eventBus().publish("mqtt.disconnect." + clientId, clientId);
                            closeFuture = Future.succeededFuture();
                        }

                        // Delete connection key to mark as disconnected immediately
                        String connectionKey = CONNECTION_KEY_PREFIX + clientId;
                        return closeFuture.compose(v -> redis.del(java.util.List.of(connectionKey)).mapEmpty());
                    } else {
                        // Client is on another node, use Redis PubSub to notify that node
                        log.info("Client {} is on node {}, sending cluster kick command", clientId, targetNode);
                        io.vertx.core.json.JsonObject kickCommand = new io.vertx.core.json.JsonObject()
                                .put("action", "kick")
                                .put("clientId", clientId)
                                .put("targetNode", targetNode)
                                .put("sourceNode", currentNode);

                        return redis.publish(KICK_CHANNEL, kickCommand.encode()).mapEmpty();
                    }
                });
    }

    /**
     * Subscribe to kick commands from other nodes (idempotent: opens at most one Redis PubSub connection per node)
     */
    public void subscribeToKickCommands() {
        if (!kickSubscribed.compareAndSet(false, true)) {
            log.debug("Already subscribed to kick channel: {}", KICK_CHANNEL);
            return;
        }

        String nodeName = config.getNodeName();

        // Create a separate Redis connection for PubSub
        RedisOptions options = new RedisOptions()
                .setConnectionString(config.getRedisConnectionString());

        Redis.createClient(vertx, options).connect()
                .onSuccess(conn -> {
                    this.kickPubSubConnection = conn;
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
                                    io.vertx.core.json.JsonObject cmd = new io.vertx.core.json.JsonObject(payload);
                                    String targetNode = cmd.getString("targetNode");
                                    String clientId = cmd.getString("clientId");

                                    // Only process if this command is for this node
                                    if (nodeName.equals(targetNode)) {
                                        log.info("Received kick command for client {} from node {}",
                                                clientId, cmd.getString("sourceNode"));
                                        ClientSession existing = localCache.remove(clientId);
                                        if (existing != null && existing.getEndpoint() != null) {
                                            existing.runOnContext(() -> {
                                                try {
                                                    MqttEndpoint ep = existing.getEndpoint();
                                                    if (ep != null && ep.isConnected()) {
                                                        ep.close();
                                                    }
                                                } catch (Exception e) {
                                                    log.warn("Error closing kicked endpoint for {}", clientId, e);
                                                }
                                            });
                                        } else {
                                            vertx.eventBus().publish("mqtt.disconnect." + clientId, clientId);
                                        }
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
                            .onFailure(err -> {
                                kickSubscribed.set(false);
                                log.error("Failed to subscribe to kick channel", err);
                            });
                })
                .onFailure(err -> {
                    kickSubscribed.set(false);
                    log.error("Failed to connect to Redis for kick subscription", err);
                });
    }

    /**
     * Close the Redis kick-command PubSub connection if open
     */
    public void stop() {
        RedisConnection conn = this.kickPubSubConnection;
        if (conn != null) {
            this.kickPubSubConnection = null;
            conn.close();
        }
        kickSubscribed.set(false);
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

    @Override
    public Future<Void> savePendingMessage(String clientId, ClientSession.PendingMessage message) {
        if (clientId == null || message == null) {
            return Future.succeededFuture();
        }
        String key = (message.getQos() == 1 ? INFLIGHT_QOS1_KEY_PREFIX : INFLIGHT_QOS2_KEY_PREFIX) + clientId;
        try {
            String json = objectMapper.writeValueAsString(message);
            return redis.hset(List.of(key, String.valueOf(message.getMessageId()), json))
                    .compose(v -> applySessionExpiry(key));
        } catch (Exception e) {
            return Future.failedFuture(e);
        }
    }

    @Override
    public Future<Void> removePendingMessage(String clientId, int qos, int messageId) {
        if (clientId == null) {
            return Future.succeededFuture();
        }
        String key = (qos == 1 ? INFLIGHT_QOS1_KEY_PREFIX : INFLIGHT_QOS2_KEY_PREFIX) + clientId;
        return redis.hdel(List.of(key, String.valueOf(messageId))).mapEmpty();
    }

    @Override
    public Future<Void> saveInboundQoS2(String clientId, int messageId) {
        if (clientId == null) {
            return Future.succeededFuture();
        }
        String key = INBOUND_QOS2_KEY_PREFIX + clientId;
        return redis.sadd(List.of(key, String.valueOf(messageId)))
                .compose(v -> applySessionExpiry(key));
    }

    @Override
    public Future<Void> removeInboundQoS2(String clientId, int messageId) {
        if (clientId == null) {
            return Future.succeededFuture();
        }
        String key = INBOUND_QOS2_KEY_PREFIX + clientId;
        return redis.srem(List.of(key, String.valueOf(messageId))).mapEmpty();
    }

    @Override
    public Future<Void> saveQueuedMessages(String clientId, Collection<ClientSession.QueuedMessage> queuedMessages) {
        if (clientId == null) {
            return Future.succeededFuture();
        }
        String key = QUEUE_KEY_PREFIX + clientId;
        if (queuedMessages == null || queuedMessages.isEmpty()) {
            return redis.del(List.of(key)).mapEmpty();
        }
        try {
            String json = objectMapper.writeValueAsString(queuedMessages);
            int expiry = config.getSessionExpiry();
            if (expiry > 0) {
                return redis.setex(key, String.valueOf(expiry), json).mapEmpty();
            }
            return redis.set(List.of(key, json)).mapEmpty();
        } catch (Exception e) {
            return Future.failedFuture(e);
        }
    }

    private Future<Void> applySessionExpiry(String key) {
        int expiry = config.getSessionExpiry();
        if (expiry > 0) {
            return redis.expire(List.of(key, String.valueOf(expiry))).mapEmpty();
        }
        return Future.succeededFuture();
    }
}
