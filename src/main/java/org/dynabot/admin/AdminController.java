package org.dynabot.admin;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.DecodeException;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;
import io.vertx.redis.client.RedisAPI;
import io.vertx.redis.client.Response;
import lombok.extern.slf4j.Slf4j;
import org.dynabot.acl.AclRule;
import org.dynabot.acl.RedisAclProvider;
import org.dynabot.auth.RedisAuthProvider;
import org.dynabot.config.AppConfig;
import org.dynabot.health.HealthProbeService;
import org.dynabot.metrics.MetricsVerticle;
import org.dynabot.mqtt.ReloadableTlsManager;
import org.dynabot.retain.LocalRetainMessageStore;
import org.dynabot.retain.RedisRetainMessageStore;
import org.dynabot.retain.RetainMessageStore;
import org.dynabot.retain.RetainedMessage;
import org.dynabot.routing.DataRoute;
import org.dynabot.routing.RouteManager;
import org.dynabot.session.RedisSessionManager;
import org.dynabot.session.ResilientRedisClient;
import org.dynabot.subscription.SubscriptionManager;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;

/**
 * Admin API Controller.
 * Handles all admin REST endpoints.
 */
@Slf4j
public class AdminController {

    private static final String SESSION_KEY_PREFIX = "dynamq:session:";
    private static final String ACTIVE_NODES_KEY = "dynamq:nodes:active";

    /**
     * Parse connectedAt field which may be in various formats:
     * - JsonObject with epochSecond/nano (Jackson serialized Instant)
     * - Number (epoch milliseconds)
     * - String (ISO format or other)
     */
    private String parseConnectedAt(JsonObject session) {
        Object connectedAtObj = session.getValue("connectedAt");
        if (connectedAtObj == null)
            return "";

        try {
            if (connectedAtObj instanceof JsonObject) {
                JsonObject cat = (JsonObject) connectedAtObj;
                long epochSecond = cat.getLong("epochSecond", 0L);
                return java.time.Instant.ofEpochSecond(epochSecond)
                        .atZone(java.time.ZoneId.systemDefault())
                        .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
            } else if (connectedAtObj instanceof Number) {
                // Could be epoch seconds or epoch millis
                long value = ((Number) connectedAtObj).longValue();
                // If value > 1e12, it's likely milliseconds
                if (value > 1_000_000_000_000L) {
                    return java.time.Instant.ofEpochMilli(value)
                            .atZone(java.time.ZoneId.systemDefault())
                            .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
                } else {
                    return java.time.Instant.ofEpochSecond(value)
                            .atZone(java.time.ZoneId.systemDefault())
                            .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
                }
            } else {
                return connectedAtObj.toString();
            }
        } catch (Exception e) {
            return connectedAtObj.toString();
        }
    }

    private static final String NODE_HEARTBEAT_KEY_PREFIX = "dynamq:node:";
    private static final String ACL_RULES_KEY = "dynamq:acl:rules";
    private static final String ACL_RULES_HASH_KEY = RedisAclProvider.ACL_RULES_HASH_KEY;
    private static final String ACL_SYNC_CHANNEL = RedisAclProvider.ACL_SYNC_CHANNEL;
    private static final String SUBSCRIPTION_KEY_PREFIX = "dynamq:subscriptions:";
    private static final int DEFAULT_SCAN_LIMIT = 100;
    private static final int MAX_SCAN_LIMIT = 500;
    private static final int MAX_SCAN_ITERATIONS = 10;

    private static final String RETAINED_ROUTE_PREFIX = "/api/admin/retained/";

    private final Vertx vertx;
    private final ResilientRedisClient redisClient;
    private final RedisAPI directRedis;
    private final ObjectMapper objectMapper;
    private final AppConfig config;
    private final RouteManager routeManager;
    private final HealthProbeService healthProbeService;
    private final RetainMessageStore retainMessageStore;
    private final boolean ownsRetainStore;
    private final AdminAuditStore auditStore;
    private final PasswordPolicy passwordPolicy;
    private volatile RedisAuthProvider authProvider;

    public AdminController(Vertx vertx, AppConfig config) {
        this(vertx, config, HealthProbeService.getShared(vertx, config), null, null);
    }

    public AdminController(Vertx vertx, AppConfig config, HealthProbeService healthProbeService) {
        this(vertx, config, healthProbeService, null, null);
    }

    public AdminController(Vertx vertx, AppConfig config, HealthProbeService healthProbeService,
            RetainMessageStore retainMessageStore, AdminAuditStore auditStore) {
        this.vertx = vertx;
        this.config = config;
        this.objectMapper = new ObjectMapper();
        this.healthProbeService = healthProbeService;
        this.redisClient = ResilientRedisClient.getShared(vertx, config);
        this.directRedis = null;
        this.routeManager = new RouteManager(vertx, config);
        if (retainMessageStore != null) {
            this.retainMessageStore = retainMessageStore;
            this.ownsRetainStore = false;
        } else {
            this.retainMessageStore = RetainMessageStore.create(vertx, config);
            this.ownsRetainStore = true;
        }
        this.auditStore = auditStore != null ? auditStore : new AdminAuditStore(vertx, config);
        this.passwordPolicy = new PasswordPolicy(config);
    }

    /**
     * Package-private constructor for unit testing with injected RedisAPI and RouteManager.
     */
    AdminController(Vertx vertx, AppConfig config, RedisAPI directRedis, RouteManager routeManager) {
        this(vertx, config, directRedis, routeManager, null, null);
    }

    /**
     * Package-private constructor for unit testing with injected dependencies.
     */
    AdminController(Vertx vertx, AppConfig config, RedisAPI directRedis, RouteManager routeManager,
            RetainMessageStore retainMessageStore, AdminAuditStore auditStore) {
        this.vertx = vertx;
        this.config = config;
        this.objectMapper = new ObjectMapper();
        this.redisClient = null;
        this.directRedis = directRedis;
        this.routeManager = routeManager;
        this.healthProbeService = HealthProbeService.getShared(vertx, config);
        if (retainMessageStore != null) {
            this.retainMessageStore = retainMessageStore;
            this.ownsRetainStore = false;
        } else {
            this.retainMessageStore = directRedis != null
                    ? new RedisRetainMessageStore(vertx, config, directRedis)
                    : new LocalRetainMessageStore(config);
            this.ownsRetainStore = true;
        }
        this.auditStore = auditStore != null ? auditStore : new AdminAuditStore(config, directRedis);
        this.passwordPolicy = new PasswordPolicy(config);
    }

    private RedisAPI redis() {
        return directRedis != null ? directRedis : (redisClient != null ? redisClient.api() : null);
    }

    private RedisAuthProvider getAuthProvider() {
        RedisAuthProvider provider = authProvider;
        if (provider == null) {
            synchronized (this) {
                provider = authProvider;
                if (provider == null) {
                    provider = directRedis != null
                            ? new RedisAuthProvider(vertx, directRedis, config)
                            : new RedisAuthProvider(vertx, config);
                    authProvider = provider;
                }
            }
        }
        return provider;
    }

    AdminAuditStore getAuditStore() {
        return auditStore;
    }

    RetainMessageStore getRetainMessageStore() {
        return retainMessageStore;
    }

    /**
     * Stop owned resources (e.g., RouteManager Pub/Sub connection).
     */
    public void stop() {
        if (routeManager != null) {
            routeManager.stop();
        }
        if (ownsRetainStore && retainMessageStore instanceof RedisRetainMessageStore redisRetainStore) {
            redisRetainStore.stop();
        }
    }

    /**
     * GET /api/admin/dashboard
     * Returns dashboard statistics
     */
    public void getDashboard(RoutingContext ctx) {
        Future<Long> clientsFuture = getClientCount();
        Future<Long> nodesFuture = getNodeCount();

        Future.all(clientsFuture, nodesFuture)
                .onSuccess(cf -> {
                    JsonObject dashboard = new JsonObject()
                            .put("connectedClients", clientsFuture.result())
                            .put("activeNodes", nodesFuture.result())
                            .put("timestamp", Instant.now().toString())
                            .put("uptime", getUptime())
                            .put("version", "1.0.0");

                    sendJson(ctx, dashboard);
                })
                .onFailure(err -> sendError(ctx, 500, err.getMessage()));
    }

    /**
     * GET /api/admin/clients
     * Returns list of connected clients
     */
    public void getClients(RoutingContext ctx) {
        RedisAPI api = redis();
        if (api == null) {
            sendError(ctx, 503, "Redis unavailable");
            return;
        }

        // Check if onlineOnly filter is requested
        boolean onlineOnly = "true".equalsIgnoreCase(ctx.request().getParam("onlineOnly"));
        String cursor = Optional.ofNullable(ctx.request().getParam("cursor")).filter(s -> !s.isBlank()).orElse("0");
        int limit = parseScanLimit(ctx.request().getParam("limit"));

        // Non-blocking cursor-based SCAN for session keys with batched MGET reads
        scanKeys(api, SESSION_KEY_PREFIX + "*", cursor, limit)
                .onSuccess(scanResult -> {
                    boolean hasMore = !"0".equals(scanResult.nextCursor);
                    if (scanResult.keys.isEmpty()) {
                        sendJson(ctx, new JsonObject()
                                .put("clients", new JsonArray())
                                .put("cursor", scanResult.nextCursor)
                                .put("nextCursor", scanResult.nextCursor)
                                .put("limit", limit)
                                .put("hasMore", hasMore));
                        return;
                    }

                    List<String> clientIds = new ArrayList<>(scanResult.keys.size());
                    List<String> sessionKeys = new ArrayList<>(scanResult.keys.size());
                    List<String> subKeys = new ArrayList<>(scanResult.keys.size());
                    List<String> connKeys = new ArrayList<>(scanResult.keys.size());
                    for (String key : scanResult.keys) {
                        String clientId = key.startsWith(SESSION_KEY_PREFIX)
                                ? key.substring(SESSION_KEY_PREFIX.length())
                                : key;
                        clientIds.add(clientId);
                        sessionKeys.add(SESSION_KEY_PREFIX + clientId);
                        subKeys.add(SUBSCRIPTION_KEY_PREFIX + clientId);
                        connKeys.add(CONNECTION_KEY_PREFIX + clientId);
                    }

                    Future<Response> sessionsFuture = api.mget(sessionKeys);
                    Future<Response> subsFuture = api.mget(subKeys);
                    Future<Response> connsFuture = api.mget(connKeys);

                    Future.all(sessionsFuture, subsFuture, connsFuture)
                            .onSuccess(cf -> {
                                Response sessionsResp = sessionsFuture.result();
                                Response subsResp = subsFuture.result();
                                Response connsResp = connsFuture.result();

                                JsonArray clients = new JsonArray();
                                for (int i = 0; i < clientIds.size(); i++) {
                                    Response sessionItem = getMultiItem(sessionsResp, i);
                                    if (sessionItem == null) {
                                        continue;
                                    }
                                    Response subItem = getMultiItem(subsResp, i);
                                    Response connItem = getMultiItem(connsResp, i);
                                    JsonObject client = buildClientInfo(clientIds.get(i), sessionItem, subItem, connItem);
                                    if (onlineOnly && !client.getBoolean("online", false)) {
                                        continue;
                                    }
                                    clients.add(client);
                                }
                                sendJson(ctx, new JsonObject()
                                        .put("clients", clients)
                                        .put("cursor", scanResult.nextCursor)
                                        .put("nextCursor", scanResult.nextCursor)
                                        .put("limit", limit)
                                        .put("hasMore", hasMore));
                            })
                            .onFailure(err -> sendError(ctx, 500, err.getMessage()));
                })
                .onFailure(err -> sendError(ctx, 500, err.getMessage()));
    }

    /**
     * GET /api/admin/clients/:clientId
     * Returns detailed info for a single client including subscriptions
     */
    public void getClientDetail(RoutingContext ctx) {
        RedisAPI api = redis();
        if (api == null) {
            sendError(ctx, 503, "Redis unavailable");
            return;
        }
        String clientId = ctx.pathParam("clientId");

        Future<io.vertx.redis.client.Response> sessionFuture = api.get(SESSION_KEY_PREFIX + clientId);
        Future<io.vertx.redis.client.Response> subsFuture = api.get(SUBSCRIPTION_KEY_PREFIX + clientId);

        Future.all(sessionFuture, subsFuture)
                .onSuccess(cf -> {
                    io.vertx.redis.client.Response sessionResponse = sessionFuture.result();
                    io.vertx.redis.client.Response subsResponse = subsFuture.result();

                    if (sessionResponse == null) {
                        sendError(ctx, 404, "Client not found: " + clientId);
                        return;
                    }

                    try {
                        JsonObject session = new JsonObject(sessionResponse.toString());

                        JsonObject result = new JsonObject()
                                .put("clientId", clientId)
                                .put("username", session.getString("username", ""))
                                .put("connectedAt", parseConnectedAt(session))
                                .put("nodeId", session.getString("nodeId", ""))
                                .put("cleanSession", session.getBoolean("cleanSession", true))
                                .put("keepAliveSeconds", session.getInteger("keepAliveSeconds", 60));

                        // Add subscriptions
                        JsonArray subscriptions = new JsonArray();
                        if (subsResponse != null) {
                            try {
                                Map<String, Integer> subs = objectMapper.readValue(
                                        subsResponse.toString(),
                                        new TypeReference<Map<String, Integer>>() {
                                        });
                                for (Map.Entry<String, Integer> entry : subs.entrySet()) {
                                    subscriptions.add(new JsonObject()
                                            .put("topic", entry.getKey())
                                            .put("qos", entry.getValue()));
                                }
                            } catch (Exception e) {
                                // ignore parse error
                            }
                        }
                        result.put("subscriptions", subscriptions);
                        result.put("subscriptionCount", subscriptions.size());

                        sendJson(ctx, result);
                    } catch (Exception e) {
                        sendError(ctx, 500, "Failed to parse client data");
                    }
                })
                .onFailure(err -> sendError(ctx, 500, err.getMessage()));
    }

    /**
     * DELETE /api/admin/clients/:clientId
     * Kicks a client
     */
    public void kickClient(RoutingContext ctx) {
        RedisAPI api = redis();
        if (api == null) {
            sendError(ctx, 503, "Redis unavailable");
            return;
        }
        String clientId = ctx.pathParam("clientId");

        // Use Event Bus to broadcast disconnect to all local verticles
        vertx.eventBus().publish("mqtt.disconnect." + clientId, clientId);
        log.info("Kick command sent for client: {}", clientId);

        // Broadcast a single kick message via Redis PubSub for cluster mode
        JsonObject kickMessage = new JsonObject()
                .put("action", "kick")
                .put("clientId", clientId)
                .put("targetNode", "*")
                .put("sourceNode", "admin-api");
        api.publish("dynamq:cluster:kick", kickMessage.encode())
                .onFailure(err -> log.warn("Failed to publish cluster kick for {}: {}", clientId, err.getMessage()));

        // Remove session, connection, subscriptions, and index set entries from Redis
        api.del(List.of(SESSION_KEY_PREFIX + clientId, CONNECTION_KEY_PREFIX + clientId, SUBSCRIPTION_KEY_PREFIX + clientId))
                .compose(r -> Future.all(
                        api.srem(List.of(RedisSessionManager.ACTIVE_SESSIONS_KEY, clientId)),
                        api.srem(List.of(RedisSessionManager.ACTIVE_CONNECTIONS_KEY, clientId)),
                        api.srem(List.of(SubscriptionManager.OFFLINE_CLIENTS_KEY, clientId)),
                        SubscriptionManager.publishOfflineRemove(api, clientId, "admin-api")))
                .onSuccess(r -> sendJson(ctx, new JsonObject()
                        .put("success", true)
                        .put("message", "Client kicked: " + clientId)))
                .onFailure(err -> sendError(ctx, 500, err.getMessage()));
    }

    /**
     * GET /api/admin/subscriptions
     * Returns all subscriptions (paginated via non-blocking Redis SCAN)
     */
    public void getSubscriptions(RoutingContext ctx) {
        RedisAPI api = redis();
        if (api == null) {
            sendError(ctx, 503, "Redis unavailable");
            return;
        }

        String cursor = Optional.ofNullable(ctx.request().getParam("cursor")).filter(s -> !s.isBlank()).orElse("0");
        int limit = parseScanLimit(ctx.request().getParam("limit"));

        scanKeys(api, SUBSCRIPTION_KEY_PREFIX + "*", cursor, limit)
                .onSuccess(scanResult -> {
                    boolean hasMore = !"0".equals(scanResult.nextCursor);
                    if (scanResult.keys.isEmpty()) {
                        sendJson(ctx, new JsonObject()
                                .put("subscriptions", new JsonArray())
                                .put("cursor", scanResult.nextCursor)
                                .put("nextCursor", scanResult.nextCursor)
                                .put("limit", limit)
                                .put("hasMore", hasMore));
                        return;
                    }

                    api.mget(scanResult.keys)
                            .onSuccess(mgetResp -> {
                                JsonArray subscriptions = new JsonArray();
                                for (int i = 0; i < scanResult.keys.size(); i++) {
                                    String key = scanResult.keys.get(i);
                                    String clientId = key.startsWith(SUBSCRIPTION_KEY_PREFIX)
                                            ? key.substring(SUBSCRIPTION_KEY_PREFIX.length())
                                            : key;
                                    Response subItem = getMultiItem(mgetResp, i);
                                    subscriptions.add(buildClientSubscriptions(clientId, subItem));
                                }
                                sendJson(ctx, new JsonObject()
                                        .put("subscriptions", subscriptions)
                                        .put("cursor", scanResult.nextCursor)
                                        .put("nextCursor", scanResult.nextCursor)
                                        .put("limit", limit)
                                        .put("hasMore", hasMore));
                            })
                            .onFailure(err -> sendError(ctx, 500, err.getMessage()));
                })
                .onFailure(err -> sendError(ctx, 500, err.getMessage()));
    }

    /**
     * GET /api/admin/cluster/nodes
     * Returns cluster node status
     */
    public void getClusterNodes(RoutingContext ctx) {
        RedisAPI api = redis();
        if (api == null) {
            sendError(ctx, 503, "Redis unavailable");
            return;
        }
        api.smembers(ACTIVE_NODES_KEY)
                .onSuccess(members -> {
                    if (members == null || members.size() == 0) {
                        sendJson(ctx, new JsonObject().put("nodes", new JsonArray()));
                        return;
                    }

                    List<Future<JsonObject>> nodeFutures = new ArrayList<>();
                    for (int i = 0; i < members.size(); i++) {
                        String nodeId = members.get(i).toString();
                        nodeFutures.add(getNodeInfo(nodeId));
                    }

                    Future.all(nodeFutures)
                            .onSuccess(cf -> {
                                JsonArray nodes = new JsonArray();
                                for (Future<JsonObject> f : nodeFutures) {
                                    if (f.result() != null) {
                                        nodes.add(f.result());
                                    }
                                }
                                sendJson(ctx, new JsonObject().put("nodes", nodes));
                            })
                            .onFailure(err -> sendError(ctx, 500, err.getMessage()));
                })
                .onFailure(err -> sendError(ctx, 500, err.getMessage()));
    }

    /**
     * GET /api/admin/acl/rules
     * Returns ACL rules from atomic Redis Hash (with legacy key fallback)
     */
    public void getAclRules(RoutingContext ctx) {
        RedisAPI api = redis();
        if (api == null) {
            sendError(ctx, 503, "Redis unavailable");
            return;
        }
        api.hgetall(ACL_RULES_HASH_KEY)
                .onSuccess(hashResponse -> {
                    if (hashResponse != null && hashResponse.size() > 0) {
                        List<AclRule> rules = new ArrayList<>();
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
                                rules.add(rule);
                            } catch (Exception e) {
                                log.warn("Failed to parse ACL rule {}: {}", key, e.getMessage());
                            }
                        }
                        rules.sort(Comparator.comparingInt(AclRule::getPriority).reversed());
                        JsonArray rulesArray = new JsonArray();
                        for (AclRule rule : rules) {
                            rulesArray.add(JsonObject.mapFrom(rule));
                        }
                        sendJson(ctx, new JsonObject().put("rules", rulesArray));
                        return;
                    }

                    // Fallback to legacy JSON array key if hash is empty
                    api.get(ACL_RULES_KEY)
                            .onSuccess(response -> {
                                if (response == null) {
                                    sendJson(ctx, new JsonObject().put("rules", new JsonArray()));
                                    return;
                                }

                                try {
                                    List<AclRule> rules = objectMapper.readValue(
                                            response.toString(),
                                            new TypeReference<List<AclRule>>() {
                                            });
                                    rules.sort(Comparator.comparingInt(AclRule::getPriority).reversed());
                                    JsonArray rulesArray = new JsonArray();
                                    for (AclRule rule : rules) {
                                        rulesArray.add(JsonObject.mapFrom(rule));
                                    }
                                    sendJson(ctx, new JsonObject().put("rules", rulesArray));
                                } catch (Exception e) {
                                    sendError(ctx, 500, "Failed to parse ACL rules");
                                }
                            })
                            .onFailure(err -> sendError(ctx, 500, err.getMessage()));
                })
                .onFailure(err -> sendError(ctx, 500, err.getMessage()));
    }

    /**
     * POST /api/admin/acl/rules
     * Atomically adds an ACL rule to Redis Hash and publishes cache invalidation
     */
    public void addAclRule(RoutingContext ctx) {
        JsonObject body = parseJsonBody(ctx);
        if (body == null) {
            sendError(ctx, 400, "Request body must be a valid JSON object");
            return;
        }

        RedisAPI api = redis();
        if (api == null) {
            sendError(ctx, 503, "Redis unavailable");
            return;
        }

        AclRule newRule = new AclRule();
        newRule.setId(UUID.randomUUID().toString());
        newRule.setClientIdPattern(body.getString("clientIdPattern", "*"));
        newRule.setUsernamePattern(body.getString("usernamePattern", "*"));
        newRule.setAction(body.getString("action", "*"));
        newRule.setTopicPattern(body.getString("topicPattern", "#"));
        newRule.setAllow(body.getBoolean("allow", true));
        newRule.setPriority(body.getInteger("priority", 0));

        try {
            String ruleJson = objectMapper.writeValueAsString(newRule);
            api.hset(List.of(ACL_RULES_HASH_KEY, newRule.getId(), ruleJson))
                    .compose(v -> publishAclSync(api, "add", newRule.getId()))
                    .onSuccess(v -> sendJson(ctx, new JsonObject()
                            .put("success", true)
                            .put("rule", JsonObject.mapFrom(newRule))))
                    .onFailure(err -> sendError(ctx, 500, err.getMessage()));
        } catch (Exception e) {
            sendError(ctx, 500, "Failed to save rule");
        }
    }

    /**
     * DELETE /api/admin/acl/rules/:ruleId
     * Atomically deletes an ACL rule from Redis Hash and publishes cache invalidation
     */
    public void deleteAclRule(RoutingContext ctx) {
        RedisAPI api = redis();
        if (api == null) {
            sendError(ctx, 503, "Redis unavailable");
            return;
        }
        String ruleId = ctx.pathParam("ruleId");
        if (ruleId == null || ruleId.isBlank()) {
            sendError(ctx, 400, "ruleId is required");
            return;
        }

        api.hdel(List.of(ACL_RULES_HASH_KEY, ruleId))
                .onSuccess(deletedCount -> {
                    if (deletedCount == null || deletedCount.toLong() == 0) {
                        sendError(ctx, 404, "Rule not found");
                        return;
                    }
                    publishAclSync(api, "delete", ruleId)
                            .onComplete(ar -> sendJson(ctx, new JsonObject()
                                    .put("success", true)
                                    .put("message", "Rule deleted")));
                })
                .onFailure(err -> sendError(ctx, 500, err.getMessage()));
    }

    private Future<Void> publishAclSync(RedisAPI api, String action, String ruleId) {
        JsonObject syncEvent = new JsonObject()
                .put("action", action)
                .put("ruleId", ruleId)
                .put("timestamp", System.currentTimeMillis());
        return api.publish(ACL_SYNC_CHANNEL, syncEvent.encode())
                .recover(err -> {
                    log.warn("Failed to publish ACL sync event: {}", err.getMessage());
                    return Future.succeededFuture();
                })
                .mapEmpty();
    }

    // ========== Data Routes API ==========

    /**
     * GET /api/admin/routes
     * Returns all data routes
     */
    public void getRoutes(RoutingContext ctx) {
        List<DataRoute> routes = routeManager.getAllRoutes();
        JsonArray routesArray = new JsonArray();
        for (DataRoute route : routes) {
            routesArray.add(JsonObject.mapFrom(route));
        }
        sendJson(ctx, new JsonObject()
                .put("routes", routesArray)
                .put("total", routes.size())
                .put("enabled", routeManager.getEnabledRouteCount()));
    }

    /**
     * POST /api/admin/routes
     * Adds a new data route
     */
    public void addRoute(RoutingContext ctx) {
        JsonObject body = parseJsonBody(ctx);
        if (body == null) {
            sendError(ctx, 400, "Request body must be a valid JSON object");
            return;
        }

        String mqttTopicPattern = readOptionalString(body, "mqttTopicPattern");
        if (mqttTopicPattern == null || mqttTopicPattern.isBlank()) {
            sendError(ctx, 400, "mqttTopicPattern is required and must be a non-empty string");
            return;
        }

        String kafkaTopic = readOptionalString(body, "kafkaTopic");
        if (kafkaTopic == null || kafkaTopic.isBlank()) {
            sendError(ctx, 400, "kafkaTopic is required and must be a non-empty string");
            return;
        }

        Object enabledVal = body.getValue("enabled");
        if (enabledVal != null && !(enabledVal instanceof Boolean)) {
            sendError(ctx, 400, "enabled must be a boolean");
            return;
        }
        boolean enabled = enabledVal == null || (Boolean) enabledVal;

        DataRoute.TransformType transformType = DataRoute.TransformType.JSON_WRAP;
        if (body.containsKey("transformType") && body.getValue("transformType") != null) {
            transformType = parseTransformType(body.getValue("transformType"));
            if (transformType == null) {
                sendError(ctx, 400, "Invalid transformType. Allowed values: "
                        + Arrays.toString(DataRoute.TransformType.values()));
                return;
            }
        }

        Object descVal = body.getValue("description");
        if (descVal != null && !(descVal instanceof String)) {
            sendError(ctx, 400, "description must be a string");
            return;
        }
        String description = descVal != null ? (String) descVal : "";

        DataRoute route = DataRoute.builder()
                .mqttTopicPattern(mqttTopicPattern.trim())
                .kafkaTopic(kafkaTopic.trim())
                .enabled(enabled)
                .transformType(transformType)
                .description(description)
                .build();

        routeManager.saveRoute(route)
                .onSuccess(saved -> sendJson(ctx, new JsonObject()
                        .put("success", true)
                        .put("route", JsonObject.mapFrom(saved))))
                .onFailure(err -> sendError(ctx, 500, err.getMessage()));
    }

    /**
     * PUT /api/admin/routes/:routeId
     * Updates a data route
     */
    public void updateRoute(RoutingContext ctx) {
        String routeId = ctx.pathParam("routeId");
        JsonObject body = parseJsonBody(ctx);
        if (body == null) {
            sendError(ctx, 400, "Request body must be a valid JSON object");
            return;
        }

        DataRoute existing = routeManager.getRoute(routeId);
        if (existing == null) {
            sendError(ctx, 404, "Route not found");
            return;
        }

        String updatedMqttPattern = existing.getMqttTopicPattern();
        if (body.containsKey("mqttTopicPattern")) {
            String val = readOptionalString(body, "mqttTopicPattern");
            if (val == null || val.isBlank()) {
                sendError(ctx, 400, "mqttTopicPattern must be a non-empty string");
                return;
            }
            updatedMqttPattern = val.trim();
        }

        String updatedKafkaTopic = existing.getKafkaTopic();
        if (body.containsKey("kafkaTopic")) {
            String val = readOptionalString(body, "kafkaTopic");
            if (val == null || val.isBlank()) {
                sendError(ctx, 400, "kafkaTopic must be a non-empty string");
                return;
            }
            updatedKafkaTopic = val.trim();
        }

        boolean updatedEnabled = existing.isEnabled();
        if (body.containsKey("enabled")) {
            Object enabledVal = body.getValue("enabled");
            if (!(enabledVal instanceof Boolean)) {
                sendError(ctx, 400, "enabled must be a boolean");
                return;
            }
            updatedEnabled = (Boolean) enabledVal;
        }

        DataRoute.TransformType updatedTransformType = existing.getTransformType();
        if (body.containsKey("transformType")) {
            DataRoute.TransformType parsed = parseTransformType(body.getValue("transformType"));
            if (parsed == null) {
                sendError(ctx, 400, "Invalid transformType. Allowed values: "
                        + Arrays.toString(DataRoute.TransformType.values()));
                return;
            }
            updatedTransformType = parsed;
        }

        String updatedDescription = existing.getDescription();
        if (body.containsKey("description")) {
            Object descVal = body.getValue("description");
            if (descVal != null && !(descVal instanceof String)) {
                sendError(ctx, 400, "description must be a string");
                return;
            }
            updatedDescription = descVal != null ? (String) descVal : "";
        }

        existing.setMqttTopicPattern(updatedMqttPattern);
        existing.setKafkaTopic(updatedKafkaTopic);
        existing.setEnabled(updatedEnabled);
        existing.setTransformType(updatedTransformType);
        existing.setDescription(updatedDescription);

        routeManager.saveRoute(existing)
                .onSuccess(saved -> sendJson(ctx, new JsonObject()
                        .put("success", true)
                        .put("route", JsonObject.mapFrom(saved))))
                .onFailure(err -> sendError(ctx, 500, err.getMessage()));
    }

    private JsonObject parseJsonBody(RoutingContext ctx) {
        if (ctx == null || ctx.body() == null) {
            return null;
        }
        try {
            return ctx.body().asJsonObject();
        } catch (DecodeException | ClassCastException e) {
            return null;
        }
    }

    private String readOptionalString(JsonObject body, String field) {
        Object val = body.getValue(field);
        return val instanceof String ? (String) val : null;
    }

    private DataRoute.TransformType parseTransformType(Object rawValue) {
        if (!(rawValue instanceof String str) || str.isBlank()) {
            return null;
        }
        try {
            return DataRoute.TransformType.valueOf(str.trim());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * DELETE /api/admin/routes/:routeId
     * Deletes a data route
     */
    public void deleteRoute(RoutingContext ctx) {
        String routeId = ctx.pathParam("routeId");

        routeManager.deleteRoute(routeId)
                .onSuccess(deleted -> {
                    if (deleted) {
                        sendJson(ctx, new JsonObject()
                                .put("success", true)
                                .put("message", "Route deleted"));
                    } else {
                        sendError(ctx, 404, "Route not found");
                    }
                })
                .onFailure(err -> sendError(ctx, 500, err.getMessage()));
    }

    /**
     * PUT /api/admin/routes/:routeId/toggle
     * Toggles a route's enabled status
     */
    public void toggleRoute(RoutingContext ctx) {
        String routeId = ctx.pathParam("routeId");

        routeManager.toggleRoute(routeId)
                .onSuccess(route -> sendJson(ctx, new JsonObject()
                        .put("success", true)
                        .put("route", JsonObject.mapFrom(route))))
                .onFailure(err -> sendError(ctx, 404, err.getMessage()));
    }

    /**
     * GET /api/admin/kafka/config
     * Returns current Kafka configuration
     */
    public void getKafkaConfig(RoutingContext ctx) {
        JsonObject kafkaConfig = new JsonObject()
                .put("enabled", config.isKafkaEnabled())
                .put("bootstrapServers", config.getKafkaBootstrapServers())
                .put("topicPrefix", config.getKafkaTopicPrefix())
                .put("producer", new JsonObject()
                        .put("acks", config.getKafkaProducerAcks())
                        .put("retries", config.getKafkaProducerRetries())
                        .put("batchSize", config.getKafkaProducerBatchSize())
                        .put("lingerMs", config.getKafkaProducerLingerMs()));

        sendJson(ctx, kafkaConfig);
    }

    /**
     * GET /api/admin/kafka/status
     * Returns Kafka connection status by probing broker reachability when enabled.
     */
    public void getKafkaStatus(RoutingContext ctx) {
        healthProbeService.checkKafka()
                .onSuccess(kafkaHealth -> {
                    boolean connected = kafkaHealth.isEnabled() && kafkaHealth.isHealthy();
                    int statusCode = (!kafkaHealth.isEnabled() || kafkaHealth.isHealthy()) ? 200 : 503;

                    JsonObject status = new JsonObject()
                            .put("status", kafkaHealth.getStatus())
                            .put("enabled", kafkaHealth.isEnabled())
                            .put("connected", connected)
                            .put("bootstrapServers", config.getKafkaBootstrapServers())
                            .put("routeCount", routeManager.getRouteCount())
                            .put("enabledRoutes", routeManager.getEnabledRouteCount());

                    if (kafkaHealth.getError() != null && !kafkaHealth.getError().isBlank()) {
                        status.put("error", kafkaHealth.getError());
                    }

                    sendJson(ctx, statusCode, status);
                })
                .onFailure(err -> sendError(ctx, 503, err.getMessage()));
    }

    private static final String METRICS_KEY_PREFIX = "dynamq:metrics:";

    /**
     * GET /api/admin/metrics/realtime
     * Returns real-time metrics for monitoring dashboard.
     * Reads cumulative metrics from Redis for cluster-wide consistency.
     */
    public void getRealtimeMetrics(RoutingContext ctx) {
        // Fetch all metrics from Redis in a single MGET call for efficiency
        List<String> metricsKeys = List.of(
                METRICS_KEY_PREFIX + "messagesReceived",
                METRICS_KEY_PREFIX + "messagesSent",
                METRICS_KEY_PREFIX + "totalConnections",
                METRICS_KEY_PREFIX + "rejectedConnections",
                METRICS_KEY_PREFIX + "messagesQos0",
                METRICS_KEY_PREFIX + "messagesQos1",
                METRICS_KEY_PREFIX + "messagesQos2",
                METRICS_KEY_PREFIX + "kafkaPublishSuccess",
                METRICS_KEY_PREFIX + "kafkaPublishFailed",
                METRICS_KEY_PREFIX + "subscriptionCount",
                MetricsVerticle.getClusterStartTimeKey() // index 10: cluster start time
        );

        // Get cluster-wide active connections (O(1) SCARD) and all metrics
        RedisAPI api = redis();
        if (api == null) {
            sendLocalMetrics(ctx);
            return;
        }
        Future<io.vertx.redis.client.Response> connectionsFuture = api.scard(RedisSessionManager.ACTIVE_CONNECTIONS_KEY);
        Future<io.vertx.redis.client.Response> metricsFuture = api.mget(metricsKeys);

        Future.all(connectionsFuture, metricsFuture)
                .onSuccess(cf -> {
                    io.vertx.redis.client.Response connectionsResponse = connectionsFuture.result();
                    io.vertx.redis.client.Response metricsResponse = metricsFuture.result();

                    long clusterActiveConnections = connectionsResponse != null ? connectionsResponse.toLong() : 0;

                    // Parse metrics from Redis response, fallback to 0 if null
                    long messagesReceived = parseMetricValue(metricsResponse, 0);
                    long messagesSent = parseMetricValue(metricsResponse, 1);
                    long totalConnections = parseMetricValue(metricsResponse, 2);
                    long rejectedConnections = parseMetricValue(metricsResponse, 3);
                    long messagesQos0 = parseMetricValue(metricsResponse, 4);
                    long messagesQos1 = parseMetricValue(metricsResponse, 5);
                    long messagesQos2 = parseMetricValue(metricsResponse, 6);
                    long kafkaPublishSuccess = parseMetricValue(metricsResponse, 7);
                    long kafkaPublishFailed = parseMetricValue(metricsResponse, 8);
                    long subscriptionCount = parseMetricValue(metricsResponse, 9);
                    long clusterStartTime = parseMetricValue(metricsResponse, 10);

                    // Calculate cluster uptime (if no cluster start time, use local uptime)
                    long clusterUptime = clusterStartTime > 0
                            ? (System.currentTimeMillis() - clusterStartTime) / 1000
                            : MetricsVerticle.getUptimeSeconds();

                    Runtime runtime = Runtime.getRuntime();
                    long totalMemory = runtime.totalMemory();
                    long freeMemory = runtime.freeMemory();
                    long usedMemory = totalMemory - freeMemory;
                    long maxMemory = runtime.maxMemory();

                    JsonObject metrics = new JsonObject()
                            .put("timestamp", Instant.now().toEpochMilli())
                            .put("uptime", clusterUptime)
                            .put("connections", new JsonObject()
                                    .put("active", clusterActiveConnections)
                                    .put("total", totalConnections)
                                    .put("rejected", rejectedConnections))
                            .put("messages", new JsonObject()
                                    .put("received", messagesReceived)
                                    .put("sent", messagesSent)
                                    .put("receiveRate", String.format("%.1f", MetricsVerticle.getClusterReceiveRate()))
                                    .put("sendRate", String.format("%.1f", MetricsVerticle.getClusterSendRate())))
                            .put("qos", new JsonObject()
                                    .put("qos0", messagesQos0)
                                    .put("qos1", messagesQos1)
                                    .put("qos2", messagesQos2))
                            .put("kafka", new JsonObject()
                                    .put("publishSuccess", kafkaPublishSuccess)
                                    .put("publishFailed", kafkaPublishFailed))
                            .put("subscriptions", subscriptionCount)
                            .put("memory", new JsonObject()
                                    .put("used", usedMemory)
                                    .put("total", totalMemory)
                                    .put("max", maxMemory)
                                    .put("free", freeMemory)
                                    .put("usedPercent", (int) (usedMemory * 100 / totalMemory)))
                            .put("system", new JsonObject()
                                    .put("availableProcessors", runtime.availableProcessors()))
                            .put("routes", new JsonObject()
                                    .put("total", routeManager != null ? routeManager.getRouteCount() : 0)
                                    .put("enabled", routeManager != null ? routeManager.getEnabledRouteCount() : 0));

                    sendJson(ctx, metrics);
                })
                .onFailure(err -> {
                    // Fallback to local metrics if Redis fails
                    log.warn("Failed to get cluster metrics from Redis, using local count: {}", err.getMessage());
                    sendLocalMetrics(ctx);
                });
    }

    /**
     * Parse a metric value from MGET response at the given index.
     */
    private long parseMetricValue(io.vertx.redis.client.Response response, int index) {
        if (response == null || response.size() <= index || response.get(index) == null) {
            return 0;
        }
        try {
            return Long.parseLong(response.get(index).toString());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /**
     * Send local metrics as fallback when Redis is unavailable.
     */
    private void sendLocalMetrics(RoutingContext ctx) {
        Runtime runtime = Runtime.getRuntime();
        long totalMemory = runtime.totalMemory();
        long freeMemory = runtime.freeMemory();
        long usedMemory = totalMemory - freeMemory;
        long maxMemory = runtime.maxMemory();

        JsonObject metrics = new JsonObject()
                .put("timestamp", Instant.now().toEpochMilli())
                .put("uptime", MetricsVerticle.getUptimeSeconds())
                .put("connections", new JsonObject()
                        .put("active", MetricsVerticle.getActiveConnections())
                        .put("total", MetricsVerticle.getTotalConnections())
                        .put("rejected", MetricsVerticle.getRejectedConnections()))
                .put("messages", new JsonObject()
                        .put("received", MetricsVerticle.getMessagesReceived())
                        .put("sent", MetricsVerticle.getMessagesSent())
                        .put("receiveRate", String.format("%.1f", MetricsVerticle.getReceiveRate()))
                        .put("sendRate", String.format("%.1f", MetricsVerticle.getSendRate())))
                .put("qos", new JsonObject()
                        .put("qos0", MetricsVerticle.getMessagesQos0())
                        .put("qos1", MetricsVerticle.getMessagesQos1())
                        .put("qos2", MetricsVerticle.getMessagesQos2()))
                .put("kafka", new JsonObject()
                        .put("publishSuccess", MetricsVerticle.getKafkaPublishSuccess())
                        .put("publishFailed", MetricsVerticle.getKafkaPublishFailed()))
                .put("subscriptions", MetricsVerticle.getSubscriptionCount())
                .put("memory", new JsonObject()
                        .put("used", usedMemory)
                        .put("total", totalMemory)
                        .put("max", maxMemory)
                        .put("free", freeMemory)
                        .put("usedPercent", (int) (usedMemory * 100 / totalMemory)))
                .put("system", new JsonObject()
                        .put("availableProcessors", runtime.availableProcessors()))
                .put("routes", new JsonObject()
                        .put("total", routeManager.getRouteCount())
                        .put("enabled", routeManager.getEnabledRouteCount()));

        sendJson(ctx, metrics);
    }

    /**
     * GET /api/admin/health
     * Returns health status for all components with HTTP 503 if any enabled dependency is DOWN.
     */
    public void getHealthStatus(RoutingContext ctx) {
        healthProbeService.checkHealth()
                .onSuccess(report -> {
                    int statusCode = report.isHealthy() ? 200 : 503;
                    JsonObject health = report.toJson("UP", config.getKafkaBootstrapServers());
                    sendJson(ctx, statusCode, health);
                })
                .onFailure(err -> sendError(ctx, 503, err.getMessage()));
    }

    // ========== Retained Messages API ==========

    /**
     * GET /api/admin/retained
     * Lists retained MQTT messages using cursor-based pagination and optional topic prefix filter.
     */
    public void getRetainedMessages(RoutingContext ctx) {
        String prefix = Optional.ofNullable(ctx.request().getParam("prefix")).orElse("");
        String cursor = Optional.ofNullable(ctx.request().getParam("cursor")).filter(s -> !s.isBlank()).orElse("0");
        int limit = parseScanLimit(ctx.request().getParam("limit"));

        retainMessageStore.list(prefix, cursor, limit)
                .onSuccess(page -> {
                    JsonArray messagesArray = new JsonArray();
                    for (RetainedMessage msg : page.messages()) {
                        byte[] payloadBytes = msg.getPayload() != null ? msg.getPayload() : new byte[0];
                        messagesArray.add(new JsonObject()
                                .put("topic", msg.getTopic())
                                .put("payload", new String(payloadBytes, StandardCharsets.UTF_8))
                                .put("payloadBase64", Base64.getEncoder().encodeToString(payloadBytes))
                                .put("payloadSize", payloadBytes.length)
                                .put("qos", msg.getQos())
                                .put("timestamp", msg.getTimestamp()));
                    }
                    sendJson(ctx, new JsonObject()
                            .put("messages", messagesArray)
                            .put("cursor", page.nextCursor())
                            .put("nextCursor", page.nextCursor())
                            .put("limit", limit)
                            .put("hasMore", page.hasMore()));
                })
                .onFailure(err -> {
                    int status = err.getMessage() != null && err.getMessage().contains("not connected") ? 503 : 500;
                    sendError(ctx, status, err.getMessage());
                });
    }

    /**
     * DELETE /api/admin/retained/* or DELETE /api/admin/retained?topic=...
     * Deletes a retained message through RetainMessageStore (propagating cluster cache invalidation).
     */
    public void deleteRetainedMessage(RoutingContext ctx) {
        String topic = extractRetainedTopic(ctx);
        if (topic == null || topic.isBlank()) {
            sendError(ctx, 400, "Topic is required");
            return;
        }

        retainMessageStore.remove(topic)
                .onSuccess(v -> sendJson(ctx, new JsonObject()
                        .put("success", true)
                        .put("topic", topic)
                        .put("message", "Retained message deleted: " + topic)))
                .onFailure(err -> {
                    int status = err.getMessage() != null && err.getMessage().contains("not connected") ? 503 : 500;
                    sendError(ctx, status, err.getMessage());
                });
    }

    private String extractRetainedTopic(RoutingContext ctx) {
        String queryTopic = ctx.request().getParam("topic");
        if (queryTopic != null && !queryTopic.isBlank()) {
            return queryTopic;
        }
        String path = ctx.request().path();
        if (path != null && path.startsWith(RETAINED_ROUTE_PREFIX)) {
            String raw = path.substring(RETAINED_ROUTE_PREFIX.length());
            if (!raw.isEmpty()) {
                return percentDecodePathSegment(raw);
            }
        }
        return null;
    }

    private static String percentDecodePathSegment(String raw) {
        try {
            // Preserve literal '+' characters in MQTT topics while decoding %XX sequences
            return URLDecoder.decode(raw.replace("+", "%2B"), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return raw;
        }
    }

    // ========== MQTT Users API ==========

    /**
     * GET /api/admin/users
     * Lists MQTT users using non-blocking Redis SCAN pagination. Never exposes passwords or hashes.
     */
    public void getUsers(RoutingContext ctx) {
        RedisAPI api = redis();
        if (api == null) {
            sendError(ctx, 503, "Redis unavailable");
            return;
        }

        String cursor = Optional.ofNullable(ctx.request().getParam("cursor")).filter(s -> !s.isBlank()).orElse("0");
        int limit = parseScanLimit(ctx.request().getParam("limit"));

        scanKeys(api, RedisAuthProvider.USER_KEY_PREFIX + "*", cursor, limit)
                .onSuccess(scanResult -> {
                    boolean hasMore = !"0".equals(scanResult.nextCursor);
                    JsonArray users = new JsonArray();
                    for (String key : scanResult.keys) {
                        String username = key.startsWith(RedisAuthProvider.USER_KEY_PREFIX)
                                ? key.substring(RedisAuthProvider.USER_KEY_PREFIX.length())
                                : key;
                        users.add(new JsonObject().put("username", username));
                    }
                    sendJson(ctx, new JsonObject()
                            .put("users", users)
                            .put("cursor", scanResult.nextCursor)
                            .put("nextCursor", scanResult.nextCursor)
                            .put("limit", limit)
                            .put("hasMore", hasMore));
                })
                .onFailure(err -> sendError(ctx, 500, err.getMessage()));
    }

    /**
     * POST /api/admin/users
     * Creates or updates an MQTT user with off-event-loop BCrypt password hashing.
     * Returns a sanitized response with zero password or hash fields.
     */
    public void createUser(RoutingContext ctx) {
        JsonObject body = parseJsonBody(ctx);
        if (body == null) {
            sendError(ctx, 400, "Request body must be a valid JSON object");
            return;
        }

        String rawUsername = readOptionalString(body, "username");
        if (rawUsername == null || rawUsername.isBlank()) {
            sendError(ctx, 400, "username is required and must be a non-empty string");
            return;
        }
        String username = rawUsername.trim();
        if (username.length() > 128 || username.chars().anyMatch(Character::isWhitespace)) {
            sendError(ctx, 400, "username must be at most 128 characters and contain no whitespace");
            return;
        }

        String password = readOptionalString(body, "password");
        Optional<String> policyViolation = passwordPolicy.validate(password);
        if (policyViolation.isPresent()) {
            sendError(ctx, 400, policyViolation.get());
            return;
        }

        RedisAPI api = redis();
        if (api == null) {
            sendError(ctx, 503, "Redis unavailable");
            return;
        }

        getAuthProvider().addUser(username, password)
                .onSuccess(v -> sendJson(ctx, 201, new JsonObject()
                        .put("success", true)
                        .put("user", new JsonObject().put("username", username))))
                .onFailure(err -> sendError(ctx, 500, err.getMessage()));
    }

    /**
     * DELETE /api/admin/users/:username
     * Removes an MQTT user from RedisAuthProvider.
     */
    public void deleteUser(RoutingContext ctx) {
        RedisAPI api = redis();
        if (api == null) {
            sendError(ctx, 503, "Redis unavailable");
            return;
        }

        String username = ctx.pathParam("username");
        if (username == null || username.isBlank()) {
            sendError(ctx, 400, "username is required");
            return;
        }

        getAuthProvider().deleteUser(username)
                .onSuccess(deleted -> {
                    if (!deleted) {
                        sendError(ctx, 404, "User not found: " + username);
                        return;
                    }
                    sendJson(ctx, new JsonObject()
                            .put("success", true)
                            .put("message", "User deleted: " + username));
                })
                .onFailure(err -> sendError(ctx, 500, err.getMessage()));
    }

    // ========== Operation Audit Log API ==========

    /**
     * GET /api/admin/audit
     * Returns paginated Admin API audit log entries (newest first).
     */
    public void getAuditLogs(RoutingContext ctx) {
        String cursor = Optional.ofNullable(ctx.request().getParam("cursor")).filter(s -> !s.isBlank()).orElse("0");
        int limit = parseScanLimit(ctx.request().getParam("limit"));

        auditStore.list(cursor, limit)
                .onSuccess(page -> sendJson(ctx, new JsonObject()
                        .put("entries", new JsonArray(page.entries()))
                        .put("cursor", page.nextCursor())
                        .put("nextCursor", page.nextCursor())
                        .put("limit", limit)
                        .put("hasMore", page.hasMore())))
                .onFailure(err -> sendError(ctx, 500, err.getMessage()));
    }

    // ========== TLS Reload API ==========

    /**
     * POST /api/admin/tls/reload
     * Validates and atomically reloads TLS certificates, private keys, and CA truststores
     * off the Vert.x event loop without restarting MQTT listeners.
     */
    public void reloadTls(RoutingContext ctx) {
        ReloadableTlsManager tlsManager = ReloadableTlsManager.getExisting(vertx);
        if (tlsManager == null) {
            if (!config.isSslEnabled() && !config.isWssEnabled()) {
                sendError(ctx, 400, "TLS is not enabled on this broker");
                return;
            }
            tlsManager = ReloadableTlsManager.getShared(vertx, config);
        }

        tlsManager.reload()
                .onSuccess(result -> {
                    JsonObject resp = new JsonObject()
                            .put("success", true)
                            .put("message", "TLS credentials reloaded")
                            .put("reloadedAt", result.reloadedAt() != null ? result.reloadedAt().toString() : null)
                            .put("reloadCount", result.reloadCount())
                            .put("certificateSubject", result.certificateSubject())
                            .put("certificateSerial", result.certificateSerial())
                            .put("certificateNotAfter", result.certificateNotAfter() != null
                                    ? result.certificateNotAfter().toString() : null)
                            .put("fingerprint", result.fingerprint());
                    sendJson(ctx, 200, resp);
                })
                .onFailure(err -> {
                    String msg = (err != null && err.getMessage() != null && !err.getMessage().isBlank())
                            ? err.getMessage()
                            : "TLS credential reload failed";
                    log.error("Manual TLS reload failed: {}", msg);
                    sendError(ctx, 400, msg);
                });
    }

    // ========== Helper Methods ==========

    private int parseScanLimit(String limitParam) {
        if (limitParam == null || limitParam.isBlank()) {
            return DEFAULT_SCAN_LIMIT;
        }
        try {
            int parsed = Integer.parseInt(limitParam);
            if (parsed <= 0) {
                return DEFAULT_SCAN_LIMIT;
            }
            return Math.min(parsed, MAX_SCAN_LIMIT);
        } catch (NumberFormatException e) {
            return DEFAULT_SCAN_LIMIT;
        }
    }

    private static final class ScanResult {
        final List<String> keys;
        final String nextCursor;

        ScanResult(List<String> keys, String nextCursor) {
            this.keys = keys;
            this.nextCursor = nextCursor;
        }
    }

    private Future<ScanResult> scanKeys(RedisAPI api, String pattern, String startCursor, int limit) {
        return scanKeysRecursive(api, pattern, startCursor, limit, 0, new LinkedHashSet<>());
    }

    private Future<ScanResult> scanKeysRecursive(RedisAPI api, String pattern, String cursor, int limit,
            int iteration, Set<String> collected) {
        int remaining = Math.max(1, limit - collected.size());
        return api.scan(List.of(cursor, "MATCH", pattern, "COUNT", String.valueOf(remaining)))
                .compose(response -> {
                    if (response == null || response.size() < 2) {
                        return Future.succeededFuture(new ScanResult(new ArrayList<>(collected), "0"));
                    }

                    String nextCursor = response.get(0).toString();
                    Response batch = response.get(1);
                    if (batch != null) {
                        for (Response item : batch) {
                            collected.add(item.toString());
                            if (collected.size() >= limit) {
                                break;
                            }
                        }
                    }

                    if ("0".equals(nextCursor) || collected.size() >= limit || iteration + 1 >= MAX_SCAN_ITERATIONS) {
                        return Future.succeededFuture(new ScanResult(new ArrayList<>(collected), nextCursor));
                    }

                    return scanKeysRecursive(api, pattern, nextCursor, limit, iteration + 1, collected);
                });
    }

    Future<Long> getClientCount() {
        RedisAPI api = redis();
        if (api == null) {
            return Future.succeededFuture(MetricsVerticle.getActiveConnections());
        }
        return api.scard(RedisSessionManager.ACTIVE_CONNECTIONS_KEY)
                .map(response -> response != null ? response.toLong() : 0L);
    }

    private Future<Long> getNodeCount() {
        RedisAPI api = redis();
        if (api == null) {
            return Future.succeededFuture(0L);
        }
        return api.scard(ACTIVE_NODES_KEY)
                .map(response -> response != null ? response.toLong() : 0L);
    }

    private static final String CONNECTION_KEY_PREFIX = "dynamq:connection:";

    private Response getMultiItem(Response multiResponse, int index) {
        if (multiResponse == null || index < 0 || index >= multiResponse.size()) {
            return null;
        }
        return multiResponse.get(index);
    }

    private JsonObject buildClientInfo(String clientId, Response sessionResponse,
            Response subsResponse, Response connectionResponse) {
        boolean isOnline = connectionResponse != null;

        int subscriptionCount = 0;
        if (subsResponse != null) {
            try {
                Map<String, Integer> subs = objectMapper.readValue(
                        subsResponse.toString(),
                        new TypeReference<Map<String, Integer>>() {
                        });
                subscriptionCount = subs.size();
            } catch (Exception e) {
                // ignore malformed subscription payload
            }
        }

        try {
            JsonObject session = new JsonObject(sessionResponse.toString());
            return new JsonObject()
                    .put("clientId", clientId)
                    .put("username", session.getString("username", ""))
                    .put("connectedAt", parseConnectedAt(session))
                    .put("nodeId", session.getString("nodeId", ""))
                    .put("cleanSession", session.getBoolean("cleanSession", true))
                    .put("subscriptionCount", subscriptionCount)
                    .put("online", isOnline);
        } catch (Exception e) {
            return new JsonObject()
                    .put("clientId", clientId)
                    .put("subscriptionCount", subscriptionCount)
                    .put("online", isOnline);
        }
    }

    private JsonObject buildClientSubscriptions(String clientId, Response response) {
        JsonObject result = new JsonObject().put("clientId", clientId);
        if (response != null) {
            try {
                Map<String, Integer> subs = objectMapper.readValue(
                        response.toString(),
                        new TypeReference<Map<String, Integer>>() {
                        });
                JsonArray topics = new JsonArray();
                for (Map.Entry<String, Integer> entry : subs.entrySet()) {
                    topics.add(new JsonObject()
                            .put("topic", entry.getKey())
                            .put("qos", entry.getValue()));
                }
                result.put("topics", topics);
            } catch (Exception e) {
                result.put("topics", new JsonArray());
            }
        } else {
            result.put("topics", new JsonArray());
        }
        return result;
    }

    private Future<JsonObject> getNodeInfo(String nodeId) {
        RedisAPI api = redis();
        if (api == null) {
            return Future.failedFuture("Redis unavailable");
        }
        Future<io.vertx.redis.client.Response> heartbeatFuture = api.get(NODE_HEARTBEAT_KEY_PREFIX + nodeId);
        Future<io.vertx.redis.client.Response> metricsFuture = api.get("dynamq:node:metrics:" + nodeId);

        return Future.all(heartbeatFuture, metricsFuture)
                .map(cf -> {
                    io.vertx.redis.client.Response heartbeatResponse = heartbeatFuture.result();
                    io.vertx.redis.client.Response metricsResponse = metricsFuture.result();

                    JsonObject node = new JsonObject()
                            .put("nodeId", nodeId)
                            .put("status", heartbeatResponse != null ? "online" : "offline");

                    if (heartbeatResponse != null) {
                        try {
                            long timestamp = Long.parseLong(heartbeatResponse.toString());
                            node.put("lastHeartbeat", Instant.ofEpochMilli(timestamp).toString());
                        } catch (Exception e) {
                            // ignore
                        }
                    }

                    // Add memory metrics if available
                    if (metricsResponse != null) {
                        try {
                            JsonObject metrics = new JsonObject(metricsResponse.toString());
                            node.put("memory", metrics);
                        } catch (Exception e) {
                            // ignore
                        }
                    }

                    return node;
                });
    }

    private String getUptime() {
        long totalSeconds = Math.max(0L, MetricsVerticle.getUptimeSeconds());
        long days = totalSeconds / 86400;
        long hours = (totalSeconds % 86400) / 3600;
        long minutes = (totalSeconds % 3600) / 60;
        long seconds = totalSeconds % 60;
        if (days > 0) {
            return String.format("%dd %dh %dm %ds", days, hours, minutes, seconds);
        }
        if (hours > 0) {
            return String.format("%dh %dm %ds", hours, minutes, seconds);
        }
        if (minutes > 0) {
            return String.format("%dm %ds", minutes, seconds);
        }
        return String.format("%ds", seconds);
    }

    private void sendJson(RoutingContext ctx, JsonObject json) {
        sendJson(ctx, 200, json);
    }

    private void sendJson(RoutingContext ctx, int statusCode, JsonObject json) {
        ctx.response()
                .setStatusCode(statusCode)
                .putHeader("Content-Type", "application/json")
                .end(json.encode());
    }

    private void sendError(RoutingContext ctx, int status, String message) {
        ctx.response()
                .setStatusCode(status)
                .putHeader("Content-Type", "application/json")
                .end(new JsonObject()
                        .put("error", true)
                        .put("message", message)
                        .encode());
    }
}
