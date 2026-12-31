package org.dynabot.session;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.mqtt.MqttEndpoint;
import io.vertx.redis.client.*;
import lombok.extern.slf4j.Slf4j;
import org.dynabot.config.AppConfig;
import org.dynabot.subscription.SubscriptionManager;
import org.dynabot.util.JsonUtils;

import java.net.URI;
import java.net.URISyntaxException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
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

    public static final String SESSION_KEY_PREFIX = "dynamq:session:";
    public static final String CONNECTION_KEY_PREFIX = "dynamq:connection:";
    public static final String LWT_KEY_PREFIX = "dynamq:lwt:";
    private static final String SUBSCRIPTION_KEY_PREFIX = "dynamq:subscriptions:";
    private static final String OFFLINE_KEY_PREFIX = "dynamq:offline:";
    private static final String INFLIGHT_QOS1_KEY_PREFIX = "dynamq:inflight:qos1:";
    private static final String INFLIGHT_QOS2_KEY_PREFIX = "dynamq:inflight:qos2:";
    private static final String INBOUND_QOS2_KEY_PREFIX = "dynamq:inbound:qos2:";
    private static final String QUEUE_KEY_PREFIX = "dynamq:queue:";
    private static final String SESSION_COUNT_KEY = "dynamq:session:count";
    public static final String ACTIVE_SESSIONS_KEY = "dynamq:sessions:active";
    public static final String ACTIVE_CONNECTIONS_KEY = "dynamq:connections:active";
    private static final String KICK_CHANNEL = "dynamq:cluster:kick";

    private static final Pattern FALLBACK_REDIS_URI_PATTERN = Pattern
            .compile("^(rediss?)://(?:.*@)?(\\[[^\\]]+\\]|[^:/?#\\s@]+)(?::(\\d+))?(?:[/?#].*)?$");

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

    static final String COMPARE_AND_DELETE_LWT_SCRIPT =
            "local val = redis.call('get', KEYS[1]) " +
            "if val and string.find(val, '\"connectionId\":\"' .. ARGV[1] .. '\"', 1, true) then " +
            "    return redis.call('del', KEYS[1]) " +
            "else " +
            "    return 0 " +
            "end";

    static final String CLAIM_CLEAN_SESSION_SCRIPT =
            "local existing = redis.call('get', KEYS[1]) " +
            "local status = 1 " +
            "if existing then " +
            "    local ok, doc = pcall(cjson.decode, existing) " +
            "    if not ok or type(doc) ~= 'table' then " +
            "        return 0 " +
            "    end " +
            "    local owner = doc['username'] " +
            "    if type(owner) ~= 'string' or string.match(owner, '^%s*$') ~= nil or owner ~= ARGV[1] then " +
            "        return 0 " +
            "    end " +
            "    status = 2 " +
            "end " +
            "for i = 1, #KEYS do " +
            "    redis.call('del', KEYS[i]) " +
            "end " +
            "redis.call('setex', KEYS[1], tonumber(ARGV[3]), ARGV[2]) " +
            "return status";

    static final String CLAIM_PERSISTENT_SESSION_SCRIPT =
            "local existing = redis.call('get', KEYS[1]) " +
            "if existing then " +
            "    local ok, doc = pcall(cjson.decode, existing) " +
            "    if not ok or type(doc) ~= 'table' then " +
            "        return {'DENIED'} " +
            "    end " +
            "    local owner = doc['username'] " +
            "    if type(owner) ~= 'string' or string.match(owner, '^%s*$') ~= nil or owner ~= ARGV[1] then " +
            "        return {'DENIED'} " +
            "    end " +
            "    return {'EXISTING', existing} " +
            "end " +
            "redis.call('setex', KEYS[1], tonumber(ARGV[3]), ARGV[2]) " +
            "return {'CREATED'}";

    private static final long MAX_REFRESH_THROTTLE_MS = 30_000L;
    private static final long MIN_REFRESH_THROTTLE_MS = 250L;
    private static final int MIN_CLEAN_SESSION_TTL_SECONDS = 60;

    private final Vertx vertx;
    private final AppConfig config;
    private final ResilientRedisClient redisClient;
    private final RedisAPI directRedis;
    private final ObjectMapper objectMapper;

    // Local cache for frequently accessed sessions
    private final ConcurrentHashMap<String, ClientSession> localCache = new ConcurrentHashMap<>();
    private final AtomicBoolean kickSubscribed = new AtomicBoolean(false);
    private volatile RedisConnection kickPubSubConnection;

    public RedisSessionManager(Vertx vertx, AppConfig config) {
        this.vertx = vertx;
        this.config = config;
        this.objectMapper = JsonUtils.getMapper();
        this.redisClient = ResilientRedisClient.getShared(vertx, config);
        this.directRedis = null;

        log.info("Redis session manager initialized with shared client: {}",
                sanitizeRedisUri(config.getRedisConnectionString()));
    }

    /**
     * Constructor with injected RedisAPI (for testing or custom Redis clients).
     */
    public RedisSessionManager(Vertx vertx, AppConfig config, RedisAPI directRedis) {
        this.vertx = vertx;
        this.config = config;
        this.objectMapper = JsonUtils.getMapper();
        this.redisClient = null;
        this.directRedis = directRedis;
    }

    private RedisAPI redis() {
        return directRedis != null ? directRedis : (redisClient != null ? redisClient.api() : null);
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

    public static String formatConnectionValue(String nodeId, String connectionId) {
        return nodeId + ":" + connectionId;
    }

    public static String extractNodeId(String connectionValue) {
        if (connectionValue == null) {
            return null;
        }
        int idx = connectionValue.lastIndexOf(':');
        return idx > 0 ? connectionValue.substring(0, idx) : connectionValue;
    }

    public static String extractConnectionId(String connectionValue) {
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
    public Future<ClientSession> createSession(String clientId, boolean cleanSession,
            String ownerUsername, boolean enforceOwnership) {
        RedisAPI api = redis();
        if (api == null) {
            return Future.failedFuture("Redis client not connected");
        }

        if (enforceOwnership) {
            if (ownerUsername == null || ownerUsername.isBlank()) {
                log.warn("Rejecting Redis session creation for clientId={}: missing authenticated owner username",
                        clientId);
                return Future.failedFuture(new SessionOwnershipException(
                        clientId, ownerUsername,
                        "Authenticated username is required to claim session for clientId=" + clientId));
            }
            return createSessionWithOwnership(api, clientId, cleanSession, ownerUsername);
        }

        String sessionKey = SESSION_KEY_PREFIX + clientId;
        if (cleanSession) {
            // Clean session: delete existing session, connection, subscriptions, offline queue, and inflight keys
            return api.del(allClientKeys(clientId))
                    .compose(v -> createNewSession(clientId, true, ownerUsername));
        } else {
            // Try to restore existing session along with inflight QoS 1/2, inbound QoS 2, and queue
            return api.get(sessionKey)
                    .compose(response -> {
                        if (response != null) {
                            try {
                                ClientSession session = objectMapper.readValue(
                                        response.toString(), ClientSession.class);
                                return finalizeRestoredSession(clientId, session, ownerUsername, false);
                            } catch (Exception e) {
                                log.warn("Failed to deserialize session, creating new: {}", clientId, e);
                                return createNewSession(clientId, false, ownerUsername);
                            }
                        } else {
                            return createNewSession(clientId, false, ownerUsername);
                        }
                    });
        }
    }

    private Future<ClientSession> createSessionWithOwnership(RedisAPI api, String clientId,
            boolean cleanSession, String ownerUsername) {
        ClientSession candidate = buildNewSession(clientId, cleanSession, ownerUsername);
        String candidateJson;
        try {
            candidateJson = objectMapper.writeValueAsString(candidate);
        } catch (Exception e) {
            return Future.failedFuture(e);
        }
        String ttlSeconds = String.valueOf(getSessionTtlSeconds(cleanSession));

        if (cleanSession) {
            List<String> keys = allClientKeys(clientId);
            List<String> evalArgs = new ArrayList<>(keys.size() + 5);
            evalArgs.add(CLAIM_CLEAN_SESSION_SCRIPT);
            evalArgs.add(String.valueOf(keys.size()));
            evalArgs.addAll(keys);
            evalArgs.add(ownerUsername);
            evalArgs.add(candidateJson);
            evalArgs.add(ttlSeconds);

            return api.eval(evalArgs)
                    .compose(res -> {
                        int status = res != null ? res.toInteger() : 0;
                        if (status == 0) {
                            log.warn("Session ownership mismatch on cleanSession=true for clientId={} requestingUser={}",
                                    clientId, ownerUsername);
                            return Future.failedFuture(new SessionOwnershipException(
                                    clientId, ownerUsername,
                                    "Session for clientId=" + clientId + " is owned by another user"));
                        }
                        return saveSession(candidate, true)
                                .compose(v -> status == 1
                                        ? api.incr(SESSION_COUNT_KEY).mapEmpty()
                                        : Future.<Void>succeededFuture())
                                .map(v -> {
                                    localCache.put(clientId, candidate);
                                    log.debug("Created clean session in Redis for: {} (connectionId={})",
                                            clientId, candidate.getConnectionId());
                                    return candidate;
                                });
                    });
        } else {
            String sessionKey = SESSION_KEY_PREFIX + clientId;
            List<String> evalArgs = List.of(
                    CLAIM_PERSISTENT_SESSION_SCRIPT,
                    "1",
                    sessionKey,
                    ownerUsername,
                    candidateJson,
                    ttlSeconds);

            return api.eval(evalArgs)
                    .compose(res -> {
                        String outcome = (res != null && res.size() > 0 && res.get(0) != null)
                                ? res.get(0).toString()
                                : "DENIED";
                        if ("DENIED".equals(outcome)) {
                            log.warn("Session ownership mismatch on cleanSession=false for clientId={} requestingUser={}",
                                    clientId, ownerUsername);
                            return Future.failedFuture(new SessionOwnershipException(
                                    clientId, ownerUsername,
                                    "Session for clientId=" + clientId + " is owned by another user"));
                        }
                        if ("CREATED".equals(outcome)) {
                            return saveSession(candidate, true)
                                    .compose(v -> api.incr(SESSION_COUNT_KEY))
                                    .map(r -> {
                                        localCache.put(clientId, candidate);
                                        log.debug("Created new persistent session in Redis for: {} (connectionId={})",
                                                clientId, candidate.getConnectionId());
                                        return candidate;
                                    });
                        }
                        String existingJson = (res != null && res.size() > 1 && res.get(1) != null)
                                ? res.get(1).toString()
                                : null;
                        if (existingJson == null) {
                            log.warn("Session ownership check returned empty payload for clientId={} requestingUser={}",
                                    clientId, ownerUsername);
                            return Future.failedFuture(new SessionOwnershipException(
                                    clientId, ownerUsername,
                                    "Session for clientId=" + clientId + " could not be verified"));
                        }
                        try {
                            ClientSession session = objectMapper.readValue(existingJson, ClientSession.class);
                            String existingOwner = session.getUsername();
                            if (existingOwner == null || existingOwner.isBlank()
                                    || !existingOwner.equals(ownerUsername)) {
                                log.warn("Session ownership mismatch after deserialization for clientId={} requestingUser={}",
                                        clientId, ownerUsername);
                                return Future.failedFuture(new SessionOwnershipException(
                                        clientId, ownerUsername,
                                        "Session for clientId=" + clientId + " is owned by another user"));
                            }
                            return finalizeRestoredSession(clientId, session, ownerUsername, true);
                        } catch (Exception e) {
                            log.warn("Failed to deserialize persisted session for ownership check on clientId={} requestingUser={}",
                                    clientId, ownerUsername, e);
                            return Future.failedFuture(new SessionOwnershipException(
                                    clientId, ownerUsername,
                                    "Persisted session for clientId=" + clientId + " could not be verified"));
                        }
                    });
        }
    }

    private Future<ClientSession> finalizeRestoredSession(String clientId, ClientSession session,
            String ownerUsername, boolean enforceOwnership) {
        session.ensureInitialized();
        if (!enforceOwnership && ownerUsername != null) {
            session.setUsername(ownerUsername);
        }
        session.setCleanSession(false);
        session.setRestored(true);
        session.setConnectionId(UUID.randomUUID().toString());
        session.setNodeId(config.getNodeName());
        session.setConnectedAt(Instant.now());
        session.touch();
        return restoreInflightState(session)
                .compose(restoredSession -> saveSession(restoredSession, true)
                        .map(v -> {
                            localCache.put(clientId, restoredSession);
                            log.debug("Restored session from Redis for: {} (connectionId={}, qos1={}, qos2={}, inboundQos2={}, queue={})",
                                    clientId,
                                    restoredSession.getConnectionId(),
                                    restoredSession.getPendingQoS1().size(),
                                    restoredSession.getPendingQoS2().size(),
                                    restoredSession.getInboundQoS2().size(),
                                    restoredSession.getPendingQueue().size());
                            return restoredSession;
                        }));
    }

    @Override
    public Future<Boolean> isSessionOwnedBy(String clientId, String ownerUsername) {
        if (ownerUsername == null || ownerUsername.isBlank()) {
            return Future.succeededFuture(false);
        }
        RedisAPI api = redis();
        if (api == null) {
            return Future.failedFuture("Redis client not connected");
        }
        String sessionKey = SESSION_KEY_PREFIX + clientId;
        return api.get(sessionKey)
                .map(response -> {
                    if (response == null) {
                        return false;
                    }
                    try {
                        ClientSession session = objectMapper.readValue(response.toString(), ClientSession.class);
                        String existingOwner = session.getUsername();
                        return existingOwner != null && !existingOwner.isBlank()
                                && existingOwner.equals(ownerUsername);
                    } catch (Exception e) {
                        log.warn("Failed to deserialize session during ownership check for clientId={}", clientId, e);
                        return false;
                    }
                });
    }

    private Future<ClientSession> restoreInflightState(ClientSession session) {
        RedisAPI api = redis();
        if (api == null) {
            return Future.failedFuture("Redis client not connected");
        }
        String clientId = session.getClientId();
        Future<Response> qos1Future = api.hgetall(INFLIGHT_QOS1_KEY_PREFIX + clientId);
        Future<Response> qos2Future = api.hgetall(INFLIGHT_QOS2_KEY_PREFIX + clientId);
        Future<Response> inboundFuture = api.smembers(INBOUND_QOS2_KEY_PREFIX + clientId);
        Future<Response> queueFuture = api.get(QUEUE_KEY_PREFIX + clientId);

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
                LWT_KEY_PREFIX + clientId,
                SUBSCRIPTION_KEY_PREFIX + clientId,
                OFFLINE_KEY_PREFIX + clientId,
                INFLIGHT_QOS1_KEY_PREFIX + clientId,
                INFLIGHT_QOS2_KEY_PREFIX + clientId,
                INBOUND_QOS2_KEY_PREFIX + clientId,
                QUEUE_KEY_PREFIX + clientId);
    }

    private ClientSession buildNewSession(String clientId, boolean cleanSession, String ownerUsername) {
        return ClientSession.builder()
                .clientId(clientId)
                .username(ownerUsername)
                .cleanSession(cleanSession)
                .connectionId(UUID.randomUUID().toString())
                .restored(false)
                .connectedAt(Instant.now())
                .lastActivityAt(Instant.now())
                .nodeId(config.getNodeName())
                .subscriptions(new ConcurrentHashMap<>())
                .pendingQoS1(new ConcurrentHashMap<>())
                .pendingQoS2(new ConcurrentHashMap<>())
                .build();
    }

    private Future<ClientSession> createNewSession(String clientId, boolean cleanSession, String ownerUsername) {
        RedisAPI api = redis();
        if (api == null) {
            return Future.failedFuture("Redis client not connected");
        }

        ClientSession session = buildNewSession(clientId, cleanSession, ownerUsername);

        return saveSession(session, true)
                .compose(v -> api.incr(SESSION_COUNT_KEY).map(r -> {
                    localCache.put(clientId, session);
                    log.debug("Created new session in Redis for: {} (connectionId={})",
                            clientId, session.getConnectionId());
                    return session;
                }));
    }

    private Future<Void> saveSession(ClientSession session, boolean writeConnectionKey) {
        RedisAPI api = redis();
        if (api == null) {
            return Future.failedFuture("Redis client not connected");
        }

        String clientId = session.getClientId();
        String sessionKey = SESSION_KEY_PREFIX + clientId;
        String connectionKey = CONNECTION_KEY_PREFIX + clientId;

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
            Future<Response> sessionFuture = api.setex(sessionKey, String.valueOf(expiry), sessionJson);
            Future<Response> sessionSetFuture = api.sadd(List.of(ACTIVE_SESSIONS_KEY, clientId));

            if (!writeConnectionKey) {
                return Future.all(sessionFuture, sessionSetFuture).mapEmpty();
            }

            // Save connection mapping (<nodeId>:<connectionId>) with bounded keep-alive TTL
            String connectionValue = formatConnectionValue(session.getNodeId(), session.getConnectionId());
            int connectionTtl = getConnectionTtlSeconds();
            session.setLastConnectionRefreshMillis(System.currentTimeMillis());

            Future<Response> connectionFuture = api.setex(
                    connectionKey,
                    String.valueOf(connectionTtl),
                    connectionValue);

            // Maintain O(1) index sets for Admin API counts
            Future<Response> connSetFuture = api.sadd(List.of(ACTIVE_CONNECTIONS_KEY, clientId));

            // Persist or clear Last Will and Testament (LWT) metadata for cluster failover delivery
            String lwtKey = LWT_KEY_PREFIX + clientId;
            Future<Response> lwtFuture;
            ClientSession.WillMessage will = session.getWillMessage();
            if (will != null && will.getTopic() != null && !will.getTopic().isEmpty()) {
                JsonObject lwtJson = new JsonObject()
                        .put("clientId", clientId)
                        .put("nodeId", session.getNodeId())
                        .put("connectionId", session.getConnectionId())
                        .put("topic", will.getTopic())
                        .put("payload", will.getPayload() != null ? will.getPayload() : new byte[0])
                        .put("qos", will.getQos())
                        .put("retain", will.isRetain());
                int lwtTtl = Math.max(connectionTtl * 2, MIN_CLEAN_SESSION_TTL_SECONDS);
                lwtFuture = api.setex(lwtKey, String.valueOf(lwtTtl), lwtJson.encode());
            } else {
                lwtFuture = api.del(List.of(lwtKey));
            }

            return Future.all(sessionFuture, connectionFuture, sessionSetFuture, connSetFuture, lwtFuture).mapEmpty();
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

        RedisAPI api = redis();
        if (api == null) {
            return Future.failedFuture("Redis client not connected");
        }

        // Fetch from Redis
        String sessionKey = SESSION_KEY_PREFIX + clientId;
        return api.get(sessionKey)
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
        // and delete the active connection key and LWT entry only if they still match this epoch.
        Future<Void> saveFuture = saveSession(session, false);
        Future<Void> releaseFuture = releaseConnection(clientId, session.getConnectionId());
        Future<Void> lwtFuture = clearWillMessage(clientId, session.getConnectionId());
        return Future.all(saveFuture, releaseFuture, lwtFuture).mapEmpty();
    }

    @Override
    public Future<Void> releaseConnection(String clientId, String connectionId) {
        if (clientId == null || connectionId == null || connectionId.isEmpty()) {
            return Future.succeededFuture();
        }
        String connectionKey = CONNECTION_KEY_PREFIX + clientId;
        String expectedValue = formatConnectionValue(config.getNodeName(), connectionId);
        return compareAndDeleteConnection(connectionKey, expectedValue, clientId);
    }

    @Override
    public Future<Void> clearWillMessage(String clientId, String connectionId) {
        if (clientId == null || connectionId == null || connectionId.isEmpty()) {
            return Future.succeededFuture();
        }
        RedisAPI api = redis();
        if (api == null) {
            return Future.succeededFuture();
        }
        String lwtKey = LWT_KEY_PREFIX + clientId;
        return api.eval(List.of(COMPARE_AND_DELETE_LWT_SCRIPT, "1", lwtKey, connectionId))
                .onFailure(err -> log.warn("Failed compare-and-delete on LWT {}: {}", lwtKey, err.getMessage()))
                .mapEmpty();
    }

    private Future<Void> compareAndDeleteConnection(String connectionKey, String expectedValue) {
        return compareAndDeleteConnection(connectionKey, expectedValue, null);
    }

    private Future<Void> compareAndDeleteConnection(String connectionKey, String expectedValue, String clientIdForIndex) {
        RedisAPI api = redis();
        if (api == null) {
            return Future.failedFuture("Redis client not connected");
        }
        return api.eval(List.of(COMPARE_AND_DELETE_SCRIPT, "1", connectionKey, expectedValue))
                .compose(res -> {
                    if (clientIdForIndex != null && res != null && res.toInteger() > 0) {
                        return api.srem(List.of(ACTIVE_CONNECTIONS_KEY, clientIdForIndex)).mapEmpty();
                    }
                    return Future.<Void>succeededFuture();
                })
                .onFailure(err -> log.warn("Failed compare-and-delete on {}: {}", connectionKey, err.getMessage()))
                .mapEmpty();
    }

    @Override
    public Future<Void> refreshConnectionTtl(ClientSession session) {
        if (session == null || session.getClientId() == null || session.getConnectionId() == null) {
            return Future.succeededFuture();
        }

        RedisAPI api = redis();
        if (api == null) {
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

        return api.eval(List.of(
                        COMPARE_AND_EXPIRE_SCRIPT,
                        "1",
                        connectionKey,
                        expectedValue,
                        String.valueOf(ttlSeconds)))
                .compose(res -> {
                    if (res != null && res.toInteger() > 0 && session.getWillMessage() != null) {
                        int lwtTtl = Math.max(ttlSeconds * 2, MIN_CLEAN_SESSION_TTL_SECONDS);
                        return api.expire(List.of(LWT_KEY_PREFIX + session.getClientId(), String.valueOf(lwtTtl)))
                                .mapEmpty();
                    }
                    return Future.<Void>succeededFuture();
                })
                .onFailure(err -> log.debug("Failed to refresh connection TTL for {}: {}",
                        session.getClientId(), err.getMessage()))
                .mapEmpty();
    }

    @Override
    public Future<Void> removeSession(String clientId, boolean permanent) {
        localCache.remove(clientId);

        RedisAPI api = redis();
        if (api == null) {
            return Future.failedFuture("Redis client not connected");
        }

        String connectionKey = CONNECTION_KEY_PREFIX + clientId;

        if (permanent) {
            return api.del(allClientKeys(clientId))
                    .compose(deleted -> {
                        Future<Response> remConn = api.srem(List.of(ACTIVE_CONNECTIONS_KEY, clientId));
                        Future<Response> remSession = api.srem(List.of(ACTIVE_SESSIONS_KEY, clientId));
                        Future<Void> remOffline = api.srem(List.of(SubscriptionManager.OFFLINE_CLIENTS_KEY, clientId))
                                .compose(res -> {
                                    if (res != null && res.toInteger() > 0) {
                                        return SubscriptionManager.publishOfflineRemove(api, clientId, "session-manager");
                                    }
                                    return Future.succeededFuture();
                                })
                                .recover(err -> {
                                    log.warn("Failed to remove offline subscription index for {}: {}",
                                            clientId, err.getMessage());
                                    return Future.succeededFuture();
                                });
                        if (deleted != null && deleted.toInteger() > 0) {
                            return Future.all(remConn, remSession, remOffline, api.decr(SESSION_COUNT_KEY)).mapEmpty();
                        }
                        return Future.all(remConn, remSession, remOffline).mapEmpty();
                    });
        } else {
            return Future.all(
                    api.del(List.of(connectionKey)),
                    api.srem(List.of(ACTIVE_CONNECTIONS_KEY, clientId))).mapEmpty();
        }
    }

    @Override
    public Future<Boolean> isClientConnected(String clientId) {
        RedisAPI api = redis();
        if (api == null) {
            return Future.failedFuture("Redis client not connected");
        }

        String connectionKey = CONNECTION_KEY_PREFIX + clientId;
        return api.exists(List.of(connectionKey))
                .map(response -> response != null && response.toInteger() > 0);
    }

    @Override
    public Future<Optional<String>> getClientNode(String clientId) {
        RedisAPI api = redis();
        if (api == null) {
            return Future.failedFuture("Redis client not connected");
        }

        String connectionKey = CONNECTION_KEY_PREFIX + clientId;
        return api.get(connectionKey)
                .map(response -> {
                    if (response != null) {
                        return Optional.ofNullable(extractNodeId(response.toString()));
                    }
                    return Optional.<String>empty();
                });
    }

    @Override
    public Future<Void> forceDisconnect(String clientId) {
        RedisAPI api = redis();
        if (api == null) {
            return Future.failedFuture("Redis client not connected");
        }

        String connectionKey = CONNECTION_KEY_PREFIX + clientId;
        return api.get(connectionKey)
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
                        return Future.all(
                                compareAndDeleteConnection(connectionKey, rawValue),
                                api.srem(List.of(ACTIVE_CONNECTIONS_KEY, clientId))).mapEmpty();
                    } else {
                        // Client is on another node, use Redis PubSub to notify that node
                        log.info("Client {} is on node {} (connectionId={}), sending cluster kick command",
                                clientId, targetNode, supersededConnectionId);
                        return api.publish(KICK_CHANNEL, kickCommand.encode())
                                .compose(v -> Future.all(
                                        compareAndDeleteConnection(connectionKey, rawValue),
                                        api.srem(List.of(ACTIVE_CONNECTIONS_KEY, clientId))).mapEmpty());
                    }
                });
    }

    /**
     * Subscribe to kick commands from other nodes (idempotent: opens at most one Redis PubSub connection per node)
     */
    public void subscribeToKickCommands() {
        if (redisClient == null) {
            return;
        }
        if (!kickSubscribed.compareAndSet(false, true)) {
            log.debug("Already subscribed to kick channel: {}", KICK_CHANNEL);
            return;
        }

        String nodeName = config.getNodeName();

        redisClient.createPubSubConnection()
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
                                    JsonObject cmd = new JsonObject(payload);
                                    String targetNode = cmd.getString("targetNode");
                                    String clientId = cmd.getString("clientId");
                                    String connectionId = cmd.getString("connectionId");

                                    // Process if this command targets this node or broadcasts to all nodes ("*")
                                    if (nodeName.equals(targetNode) || "*".equals(targetNode)) {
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
        this.kickPubSubConnection = null;
        if (conn != null) {
            try {
                conn.close();
            } catch (Exception e) {
                log.debug("Error closing kick subscription connection: {}", e.getMessage());
            }
        }
        kickSubscribed.set(false);
    }

    @Override
    public Future<Long> getSessionCount() {
        RedisAPI api = redis();
        if (api == null) {
            return Future.failedFuture("Redis client not connected");
        }

        // Use dedicated counter instead of KEYS command for O(1) performance
        return api.get(SESSION_COUNT_KEY)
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
        RedisAPI api = redis();
        if (api == null) {
            return Future.failedFuture("Redis client not connected");
        }
        String key = (message.getQos() == 1 ? INFLIGHT_QOS1_KEY_PREFIX : INFLIGHT_QOS2_KEY_PREFIX) + clientId;
        try {
            String json = objectMapper.writeValueAsString(message);
            return api.hset(List.of(key, String.valueOf(message.getMessageId()), json))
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
        RedisAPI api = redis();
        if (api == null) {
            return Future.failedFuture("Redis client not connected");
        }
        String key = (qos == 1 ? INFLIGHT_QOS1_KEY_PREFIX : INFLIGHT_QOS2_KEY_PREFIX) + clientId;
        return api.hdel(List.of(key, String.valueOf(messageId))).mapEmpty();
    }

    @Override
    public Future<Void> saveInboundQoS2(String clientId, int messageId) {
        if (clientId == null) {
            return Future.succeededFuture();
        }
        RedisAPI api = redis();
        if (api == null) {
            return Future.failedFuture("Redis client not connected");
        }
        String key = INBOUND_QOS2_KEY_PREFIX + clientId;
        return api.sadd(List.of(key, String.valueOf(messageId)))
                .compose(v -> applySessionExpiry(key));
    }

    @Override
    public Future<Void> removeInboundQoS2(String clientId, int messageId) {
        if (clientId == null) {
            return Future.succeededFuture();
        }
        RedisAPI api = redis();
        if (api == null) {
            return Future.failedFuture("Redis client not connected");
        }
        String key = INBOUND_QOS2_KEY_PREFIX + clientId;
        return api.srem(List.of(key, String.valueOf(messageId))).mapEmpty();
    }

    @Override
    public Future<Void> saveQueuedMessages(String clientId, Collection<ClientSession.QueuedMessage> queuedMessages) {
        if (clientId == null) {
            return Future.succeededFuture();
        }
        RedisAPI api = redis();
        if (api == null) {
            return Future.failedFuture("Redis client not connected");
        }
        String key = QUEUE_KEY_PREFIX + clientId;
        if (queuedMessages == null || queuedMessages.isEmpty()) {
            return api.del(List.of(key)).mapEmpty();
        }
        try {
            String json = objectMapper.writeValueAsString(queuedMessages);
            int expiry = config.getSessionExpiry();
            if (expiry > 0) {
                return api.setex(key, String.valueOf(expiry), json).mapEmpty();
            }
            return api.set(List.of(key, json)).mapEmpty();
        } catch (Exception e) {
            return Future.failedFuture(e);
        }
    }

    private Future<Void> applySessionExpiry(String key) {
        RedisAPI api = redis();
        if (api == null) {
            return Future.succeededFuture();
        }
        int expiry = config.getSessionExpiry();
        if (expiry > 0) {
            return api.expire(List.of(key, String.valueOf(expiry))).mapEmpty();
        }
        return Future.succeededFuture();
    }
}
