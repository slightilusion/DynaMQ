package org.dynabot.admin;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;
import io.vertx.redis.client.RedisAPI;
import io.vertx.redis.client.Response;
import lombok.extern.slf4j.Slf4j;
import org.dynabot.acl.AclRule;
import org.dynabot.config.AppConfig;
import org.dynabot.health.HealthProbeService;
import org.dynabot.metrics.MetricsVerticle;
import org.dynabot.routing.DataRoute;
import org.dynabot.routing.RouteManager;
import org.dynabot.session.RedisSessionManager;
import org.dynabot.session.ResilientRedisClient;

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
    private static final String SUBSCRIPTION_KEY_PREFIX = "dynamq:subscriptions:";
    private static final int DEFAULT_SCAN_LIMIT = 100;
    private static final int MAX_SCAN_LIMIT = 1000;

    private final Vertx vertx;
    private final ResilientRedisClient redisClient;
    private final RedisAPI directRedis;
    private final ObjectMapper objectMapper;
    private final AppConfig config;
    private final RouteManager routeManager;
    private final HealthProbeService healthProbeService;

    public AdminController(Vertx vertx, AppConfig config) {
        this(vertx, config, HealthProbeService.getShared(vertx, config));
    }

    public AdminController(Vertx vertx, AppConfig config, HealthProbeService healthProbeService) {
        this.vertx = vertx;
        this.config = config;
        this.objectMapper = new ObjectMapper();
        this.healthProbeService = healthProbeService;
        this.redisClient = ResilientRedisClient.getShared(vertx, config);
        this.directRedis = null;

        // Initialize RouteManager
        this.routeManager = new RouteManager(vertx, config);
    }

    /**
     * Package-private constructor for unit testing with injected RedisAPI and RouteManager.
     */
    AdminController(Vertx vertx, AppConfig config, RedisAPI directRedis, RouteManager routeManager) {
        this.vertx = vertx;
        this.config = config;
        this.objectMapper = new ObjectMapper();
        this.redisClient = null;
        this.directRedis = directRedis;
        this.routeManager = routeManager;
        this.healthProbeService = HealthProbeService.getShared(vertx, config);
    }

    private RedisAPI redis() {
        return directRedis != null ? directRedis : (redisClient != null ? redisClient.api() : null);
    }

    /**
     * Stop owned resources (e.g., RouteManager Pub/Sub connection).
     */
    public void stop() {
        if (routeManager != null) {
            routeManager.stop();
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

        // Non-blocking cursor-based SCAN for session keys
        scanKeys(api, SESSION_KEY_PREFIX + "*", cursor, limit)
                .onSuccess(scanResult -> {
                    if (scanResult.keys.isEmpty()) {
                        sendJson(ctx, new JsonObject()
                                .put("clients", new JsonArray())
                                .put("cursor", scanResult.nextCursor)
                                .put("hasMore", !"0".equals(scanResult.nextCursor)));
                        return;
                    }

                    List<Future<JsonObject>> clientFutures = new ArrayList<>();
                    for (String key : scanResult.keys) {
                        String clientId = key.replace(SESSION_KEY_PREFIX, "");
                        clientFutures.add(getClientInfo(clientId));
                    }

                    Future.all(clientFutures)
                            .onSuccess(cf -> {
                                JsonArray clients = new JsonArray();
                                for (Future<JsonObject> f : clientFutures) {
                                    if (f.result() != null) {
                                        JsonObject client = f.result();
                                        // If onlineOnly filter is active, skip offline clients
                                        if (onlineOnly && !client.getBoolean("online", false)) {
                                            continue;
                                        }
                                        clients.add(client);
                                    }
                                }
                                sendJson(ctx, new JsonObject()
                                        .put("clients", clients)
                                        .put("cursor", scanResult.nextCursor)
                                        .put("hasMore", !"0".equals(scanResult.nextCursor)));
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

        // Also broadcast via Redis for cluster mode
        api.smembers(ACTIVE_NODES_KEY)
                .onSuccess(nodes -> {
                    if (nodes != null && nodes.size() > 0) {
                        for (int i = 0; i < nodes.size(); i++) {
                            String targetNode = nodes.get(i).toString();
                            JsonObject kickMessage = new JsonObject()
                                    .put("action", "kick")
                                    .put("clientId", clientId)
                                    .put("targetNode", targetNode)
                                    .put("sourceNode", "admin-api");
                            api.publish("dynamq:cluster:kick", kickMessage.encode());
                        }
                    }
                });

        // Remove session, connection, subscriptions, and index set entries from Redis
        api.del(List.of(SESSION_KEY_PREFIX + clientId, CONNECTION_KEY_PREFIX + clientId, SUBSCRIPTION_KEY_PREFIX + clientId))
                .compose(r -> Future.all(
                        api.srem(List.of(RedisSessionManager.ACTIVE_SESSIONS_KEY, clientId)),
                        api.srem(List.of(RedisSessionManager.ACTIVE_CONNECTIONS_KEY, clientId))))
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
                    if (scanResult.keys.isEmpty()) {
                        sendJson(ctx, new JsonObject()
                                .put("subscriptions", new JsonArray())
                                .put("cursor", scanResult.nextCursor)
                                .put("hasMore", !"0".equals(scanResult.nextCursor)));
                        return;
                    }

                    List<Future<JsonObject>> subFutures = new ArrayList<>();
                    for (String key : scanResult.keys) {
                        String clientId = key.replace(SUBSCRIPTION_KEY_PREFIX, "");
                        subFutures.add(getClientSubscriptions(clientId));
                    }

                    Future.all(subFutures)
                            .onSuccess(cf -> {
                                JsonArray subscriptions = new JsonArray();
                                for (Future<JsonObject> f : subFutures) {
                                    if (f.result() != null) {
                                        subscriptions.add(f.result());
                                    }
                                }
                                sendJson(ctx, new JsonObject()
                                        .put("subscriptions", subscriptions)
                                        .put("cursor", scanResult.nextCursor)
                                        .put("hasMore", !"0".equals(scanResult.nextCursor)));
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
     * Returns ACL rules
     */
    public void getAclRules(RoutingContext ctx) {
        RedisAPI api = redis();
        if (api == null) {
            sendError(ctx, 503, "Redis unavailable");
            return;
        }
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
    }

    /**
     * POST /api/admin/acl/rules
     * Adds an ACL rule
     */
    public void addAclRule(RoutingContext ctx) {
        JsonObject body = ctx.body().asJsonObject();

        AclRule newRule = new AclRule();
        newRule.setId(UUID.randomUUID().toString());
        newRule.setClientIdPattern(body.getString("clientIdPattern", "*"));
        newRule.setUsernamePattern(body.getString("usernamePattern", "*"));
        newRule.setAction(body.getString("action", "*"));
        newRule.setTopicPattern(body.getString("topicPattern", "#"));
        newRule.setAllow(body.getBoolean("allow", true));
        newRule.setPriority(body.getInteger("priority", 0));

        // Get existing rules, add new one, save
        RedisAPI api = redis();
        if (api == null) {
            sendError(ctx, 503, "Redis unavailable");
            return;
        }
        api.get(ACL_RULES_KEY)
                .onSuccess(response -> {
                    List<AclRule> rules = new ArrayList<>();
                    if (response != null) {
                        try {
                            rules = objectMapper.readValue(
                                    response.toString(),
                                    new TypeReference<List<AclRule>>() {
                                    });
                        } catch (Exception e) {
                            log.error("Failed to parse existing rules", e);
                        }
                    }

                    rules.add(newRule);
                    rules.sort(Comparator.comparingInt(AclRule::getPriority).reversed());

                    try {
                        String json = objectMapper.writeValueAsString(rules);
                        api.set(List.of(ACL_RULES_KEY, json))
                                .onSuccess(v -> sendJson(ctx, new JsonObject()
                                        .put("success", true)
                                        .put("rule", JsonObject.mapFrom(newRule))))
                                .onFailure(err -> sendError(ctx, 500, err.getMessage()));
                    } catch (Exception e) {
                        sendError(ctx, 500, "Failed to save rule");
                    }
                })
                .onFailure(err -> sendError(ctx, 500, err.getMessage()));
    }

    /**
     * DELETE /api/admin/acl/rules/:ruleId
     * Deletes an ACL rule
     */
    public void deleteAclRule(RoutingContext ctx) {
        RedisAPI api = redis();
        if (api == null) {
            sendError(ctx, 503, "Redis unavailable");
            return;
        }
        String ruleId = ctx.pathParam("ruleId");

        api.get(ACL_RULES_KEY)
                .onSuccess(response -> {
                    if (response == null) {
                        sendError(ctx, 404, "Rule not found");
                        return;
                    }

                    try {
                        List<AclRule> rules = objectMapper.readValue(
                                response.toString(),
                                new TypeReference<List<AclRule>>() {
                                });

                        boolean removed = rules.removeIf(r -> r.getId().equals(ruleId));
                        if (!removed) {
                            sendError(ctx, 404, "Rule not found");
                            return;
                        }

                        String json = objectMapper.writeValueAsString(rules);
                        api.set(List.of(ACL_RULES_KEY, json))
                                .onSuccess(v -> sendJson(ctx, new JsonObject()
                                        .put("success", true)
                                        .put("message", "Rule deleted")))
                                .onFailure(err -> sendError(ctx, 500, err.getMessage()));
                    } catch (Exception e) {
                        sendError(ctx, 500, "Failed to delete rule");
                    }
                })
                .onFailure(err -> sendError(ctx, 500, err.getMessage()));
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
        JsonObject body = ctx.body().asJsonObject();

        DataRoute route = DataRoute.builder()
                .mqttTopicPattern(body.getString("mqttTopicPattern"))
                .kafkaTopic(body.getString("kafkaTopic"))
                .enabled(body.getBoolean("enabled", true))
                .transformType(DataRoute.TransformType.valueOf(
                        body.getString("transformType", "JSON_WRAP")))
                .description(body.getString("description", ""))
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
        JsonObject body = ctx.body().asJsonObject();

        DataRoute existing = routeManager.getRoute(routeId);
        if (existing == null) {
            sendError(ctx, 404, "Route not found");
            return;
        }

        existing.setMqttTopicPattern(body.getString("mqttTopicPattern", existing.getMqttTopicPattern()));
        existing.setKafkaTopic(body.getString("kafkaTopic", existing.getKafkaTopic()));
        existing.setEnabled(body.getBoolean("enabled", existing.isEnabled()));
        if (body.containsKey("transformType")) {
            existing.setTransformType(DataRoute.TransformType.valueOf(body.getString("transformType")));
        }
        existing.setDescription(body.getString("description", existing.getDescription()));

        routeManager.saveRoute(existing)
                .onSuccess(saved -> sendJson(ctx, new JsonObject()
                        .put("success", true)
                        .put("route", JsonObject.mapFrom(saved))))
                .onFailure(err -> sendError(ctx, 500, err.getMessage()));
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
        return scanKeysRecursive(api, pattern, startCursor, limit, new LinkedHashSet<>());
    }

    private Future<ScanResult> scanKeysRecursive(RedisAPI api, String pattern, String cursor, int limit,
            Set<String> collected) {
        int remaining = Math.max(1, limit - collected.size());
        return api.scan(List.of(cursor, "MATCH", pattern, "COUNT", String.valueOf(Math.max(remaining, 50))))
                .compose(response -> {
                    if (response == null || response.size() < 2) {
                        return Future.succeededFuture(new ScanResult(new ArrayList<>(collected), "0"));
                    }

                    String nextCursor = response.get(0).toString();
                    Response batch = response.get(1);
                    if (batch != null) {
                        for (Response item : batch) {
                            collected.add(item.toString());
                        }
                    }

                    if ("0".equals(nextCursor) || collected.size() >= limit) {
                        return Future.succeededFuture(new ScanResult(new ArrayList<>(collected), nextCursor));
                    }

                    return scanKeysRecursive(api, pattern, nextCursor, limit, collected);
                });
    }

    Future<Long> getClientCount() {
        RedisAPI api = redis();
        if (api == null) {
            return Future.succeededFuture(0L);
        }
        return api.scard(RedisSessionManager.ACTIVE_SESSIONS_KEY)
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

    private Future<JsonObject> getClientInfo(String clientId) {
        RedisAPI api = redis();
        if (api == null) {
            return Future.failedFuture("Redis unavailable");
        }
        Future<io.vertx.redis.client.Response> sessionFuture = api.get(SESSION_KEY_PREFIX + clientId);
        Future<io.vertx.redis.client.Response> subsFuture = api.get(SUBSCRIPTION_KEY_PREFIX + clientId);
        Future<io.vertx.redis.client.Response> connectionFuture = api
                .exists(java.util.List.of(CONNECTION_KEY_PREFIX + clientId));

        return Future.all(sessionFuture, subsFuture, connectionFuture)
                .map(cf -> {
                    io.vertx.redis.client.Response sessionResponse = sessionFuture.result();
                    io.vertx.redis.client.Response subsResponse = subsFuture.result();
                    io.vertx.redis.client.Response connectionResponse = connectionFuture.result();

                    if (sessionResponse == null)
                        return null;

                    // Check if client is online (connection key exists)
                    boolean isOnline = connectionResponse != null && connectionResponse.toInteger() > 0;

                    // Count subscriptions
                    int subscriptionCount = 0;
                    if (subsResponse != null) {
                        try {
                            Map<String, Integer> subs = objectMapper.readValue(
                                    subsResponse.toString(),
                                    new TypeReference<Map<String, Integer>>() {
                                    });
                            subscriptionCount = subs.size();
                        } catch (Exception e) {
                            // ignore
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
                        return new JsonObject().put("clientId", clientId).put("subscriptionCount", 0).put("online",
                                false);
                    }
                });
    }

    private Future<JsonObject> getClientSubscriptions(String clientId) {
        RedisAPI api = redis();
        if (api == null) {
            return Future.failedFuture("Redis unavailable");
        }
        return api.get(SUBSCRIPTION_KEY_PREFIX + clientId)
                .map(response -> {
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
                });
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
        // This would be calculated from application start time
        return "N/A";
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
