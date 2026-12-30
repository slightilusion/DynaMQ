package org.dynabot.cluster;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.netty.handler.codec.mqtt.MqttQoS;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.eventbus.DeliveryOptions;
import io.vertx.core.eventbus.MessageConsumer;
import io.vertx.core.json.JsonObject;
import io.vertx.mqtt.MqttEndpoint;
import io.vertx.redis.client.RedisAPI;
import io.vertx.redis.client.RedisConnection;
import lombok.extern.slf4j.Slf4j;
import org.dynabot.acl.AclProvider;
import org.dynabot.config.AppConfig;
import org.dynabot.metrics.MetricsVerticle;
import org.dynabot.mqtt.delivery.OutboundMessageDelivery;
import org.dynabot.session.ClientSession;
import org.dynabot.session.ResilientRedisClient;
import org.dynabot.session.SessionManager;
import org.dynabot.subscription.SubscriptionManager;
import org.dynabot.util.JsonUtils;

import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Handles message routing across cluster nodes.
 * Uses Redis PubSub for cross-node communication when nodes are on different
 * JVMs.
 * Falls back to Vert.x Event Bus for same-JVM communication.
 */
@Slf4j
public class ClusterMessageRouter {

    private static final String CLUSTER_PUBLISH_CHANNEL = "dynamq:cluster:publish";
    private static final String NODE_PUBLISH_PREFIX = "dynamq:node:";
    private static final String EVENT_BUS_PREFIX = "dynamq.node.";

    private final Vertx vertx;
    private final SessionManager sessionManager;
    private final SubscriptionManager subscriptionManager;
    private final AppConfig config;
    private final String nodeId;
    private final boolean clusterEnabled;
    private final boolean redisEnabled;

    private ResilientRedisClient redisClient;
    private volatile RedisConnection pubsubConnection;
    private ObjectMapper objectMapper;
    private final List<MessageConsumer<?>> eventBusConsumers = new ArrayList<>();
    private volatile AclProvider aclProvider;
    private volatile OutboundMessageDelivery outboundDelivery;

    public void setAclProvider(AclProvider aclProvider) {
        this.aclProvider = aclProvider;
    }

    public void setOutboundDelivery(OutboundMessageDelivery outboundDelivery) {
        this.outboundDelivery = outboundDelivery;
    }

    public ClusterMessageRouter(Vertx vertx, SessionManager sessionManager, AppConfig config) {
        this(vertx, sessionManager, null, config);
    }

    public ClusterMessageRouter(Vertx vertx, SessionManager sessionManager, SubscriptionManager subscriptionManager,
            AppConfig config) {
        this.vertx = vertx;
        this.sessionManager = sessionManager;
        this.subscriptionManager = subscriptionManager;
        this.config = config;
        this.nodeId = config.getNodeName();
        this.clusterEnabled = config.isClusterEnabled();
        this.redisEnabled = config.isRedisEnabled();

        // Register direct node delivery consumer once per node (used by KafkaCommandConsumer)
        registerDirectDeliveryConsumer();

        if (clusterEnabled) {
            this.objectMapper = JsonUtils.getMapper();
            registerEventBusHandlers();

            if (redisEnabled) {
                initializeRedis();
            }

            log.info("Cluster message router initialized for node: {} (redis={})", nodeId, redisEnabled);
        }
    }

    /**
     * Initialize Redis for PubSub
     */
    private void initializeRedis() {
        this.redisClient = ResilientRedisClient.getShared(vertx, config);

        // Create separate connection for PubSub subscription
        redisClient.createPubSubConnection()
                .onSuccess(conn -> {
                    this.pubsubConnection = conn;
                    setupPubSubHandler(conn);
                    subscribeToChannels(conn);
                })
                .onFailure(err -> log.error("Failed to connect to Redis for PubSub", err));
    }

    /**
     * Setup PubSub message handler
     */
    private void setupPubSubHandler(RedisConnection conn) {
        conn.handler(message -> {
            if (message.size() >= 3) {
                String type = message.get(0).toString();
                if ("message".equals(type)) {
                    String channel = message.get(1).toString();
                    String payload = message.get(2).toString();
                    handleRedisPubSubMessage(channel, payload);
                }
            }
        });
    }

    /**
     * Subscribe to Redis channels
     */
    private void subscribeToChannels(RedisConnection conn) {
        String nodeChannel = NODE_PUBLISH_PREFIX + nodeId;

        RedisAPI.api(conn).subscribe(List.of(CLUSTER_PUBLISH_CHANNEL, nodeChannel))
                .onSuccess(v -> log.info("Subscribed to Redis channels: {}, {}", CLUSTER_PUBLISH_CHANNEL, nodeChannel))
                .onFailure(err -> log.error("Failed to subscribe to Redis channels", err));
    }

    /**
     * Handle incoming message from Redis PubSub
     */
    private void handleRedisPubSubMessage(String channel, String payload) {
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> message = objectMapper.readValue(payload, Map.class);

            String sourceNode = (String) message.get("sourceNode");

            // Skip messages from self
            if (nodeId.equals(sourceNode)) {
                return;
            }

            String clientId = (String) message.get("clientId");
            String topic = (String) message.get("topic");
            String payloadBase64 = (String) message.get("payload");
            byte[] messagePayload = payloadBase64 != null ? Base64.getDecoder().decode(payloadBase64) : new byte[0];
            int qos = message.get("qos") != null ? ((Number) message.get("qos")).intValue() : 0;
            boolean retain = message.get("retain") != null && (Boolean) message.get("retain");

            log.debug("Received Redis message: channel={}, clientId={}, topic={}", channel, clientId, topic);

            if (clientId != null) {
                // Targeted message
                deliverLocally(clientId, topic, messagePayload, qos, retain);
            } else if (topic != null) {
                // Broadcast message - deliver to all matching local subscribers
                // This is handled by the handlers that receive the message
                handleBroadcastMessage(topic, messagePayload, qos, retain, (String) message.get("excludeClientId"));
            }
        } catch (Exception e) {
            log.error("Failed to handle Redis PubSub message", e);
        }
    }

    /**
     * Handle broadcast message directly to local subscribers using the node-shared SubscriptionManager.
     * Never re-publishes to a clustered Event Bus address.
     */
    private void handleBroadcastMessage(String topic, byte[] payload, int qos, boolean retain, String excludeClientId) {
        if (subscriptionManager == null) {
            return;
        }

        Map<String, Integer> subscribers = subscriptionManager.findMatchingSubscribers(topic);
        if (subscribers.isEmpty()) {
            return;
        }

        for (Map.Entry<String, Integer> entry : subscribers.entrySet()) {
            String subscriberClientId = entry.getKey();
            if (subscriberClientId.equals(excludeClientId)) {
                continue;
            }

            int subscriberQos = entry.getValue();
            int effectiveQos = Math.min(qos, subscriberQos);
            deliverLocally(subscriberClientId, topic, payload, effectiveQos, retain);
        }
    }

    /**
     * Register direct node delivery consumer (e.g., for KafkaCommandConsumer) once per node
     */
    private void registerDirectDeliveryConsumer() {
        MessageConsumer<JsonObject> deliverConsumer = vertx.eventBus()
                .<JsonObject>consumer("mqtt.deliver." + nodeId, message -> {
                    JsonObject body = message.body();
                    String clientId = body.getString("clientId");
                    String topic = body.getString("topic");
                    byte[] payload = body.getBinary("payload");
                    int qos = body.getInteger("qos", 0);
                    deliverLocally(clientId, topic, payload != null ? payload : new byte[0], qos, false);
                });
        eventBusConsumers.add(deliverConsumer);

        MessageConsumer<JsonObject> localPublishConsumer = vertx.eventBus()
                .<JsonObject>consumer("mqtt.local.publish", message -> {
                    JsonObject body = message.body();
                    String topic = body.getString("topic");
                    byte[] payload = body.getBinary("payload");
                    int qos = body.getInteger("qos", 0);
                    String excludeClientId = body.getString("excludeClientId");
                    handleBroadcastMessage(topic, payload != null ? payload : new byte[0], qos, false,
                            excludeClientId);
                });
        eventBusConsumers.add(localPublishConsumer);
    }

    /**
     * Register Event Bus handlers once per node for cluster communication
     */
    private void registerEventBusHandlers() {
        // Handle messages addressed to this specific node via Event Bus
        MessageConsumer<JsonObject> nodeConsumer = vertx.eventBus()
                .<JsonObject>consumer(EVENT_BUS_PREFIX + nodeId, message -> {
                    handleEventBusMessage(message.body());
                });
        eventBusConsumers.add(nodeConsumer);

        // Broadcast address for Event Bus clustering (fallback if Redis PubSub is disabled)
        // Consumed once per node and routed directly to local subscribers without re-publishing
        MessageConsumer<JsonObject> broadcastConsumer = vertx.eventBus()
                .<JsonObject>consumer("dynamq.cluster.broadcast", message -> {
                    JsonObject body = message.body();
                    String sourceNode = body.getString("sourceNode");
                    if (nodeId.equals(sourceNode)) {
                        return; // Skip our own broadcast
                    }

                    String topic = body.getString("topic");
                    byte[] payload = body.getBinary("payload");
                    int qos = body.getInteger("qos", 0);
                    boolean retain = body.getBoolean("retain", false);
                    String excludeClientId = body.getString("excludeClientId");

                    handleBroadcastMessage(topic, payload != null ? payload : new byte[0], qos, retain,
                            excludeClientId);
                });
        eventBusConsumers.add(broadcastConsumer);

        log.debug("Registered Event Bus handlers at: {}{} and dynamq.cluster.broadcast", EVENT_BUS_PREFIX, nodeId);
    }

    /**
     * Handle incoming message from Vert.x Event Bus
     */
    private void handleEventBusMessage(JsonObject message) {
        String clientId = message.getString("clientId");
        String topic = message.getString("topic");
        byte[] payload = message.getBinary("payload");
        int qos = message.getInteger("qos", 0);
        boolean retain = message.getBoolean("retain", false);

        log.debug("Received Event Bus message for client {}: topic={}", clientId, topic);

        // Deliver to local client if connected
        deliverLocally(clientId, topic, payload, qos, retain);
    }

    /**
     * Deliver message to a local client on its owning Vert.x event loop context
     */
    private void deliverToClient(ClientSession session, String topic, byte[] payload, int qos, boolean retain) {
        Runnable doDeliver = () -> session.runOnContext(() -> {
            OutboundMessageDelivery delivery = this.outboundDelivery;
            if (delivery != null) {
                delivery.deliver(session, topic, Buffer.buffer(payload), qos, false);
                MetricsVerticle.incrementMessagesSent();
                log.debug("Delivered message to {}: topic={}", session.getClientId(), topic);
                return;
            }
            MqttEndpoint endpoint = session.getEndpoint();
            if (endpoint != null && endpoint.isConnected()) {
                int messageId = qos > 0 ? session.nextMessageId() : 0;

                endpoint.publish(
                        topic,
                        Buffer.buffer(payload),
                        MqttQoS.valueOf(qos),
                        false,
                        false,
                        messageId);
                MetricsVerticle.incrementMessagesSent();

                log.debug("Delivered message to {}: topic={}", session.getClientId(), topic);
            }
        });

        AclProvider acl = this.aclProvider;
        if (acl != null) {
            acl.checkPermission(session.getClientId(), session.getUsername(), AclProvider.ACTION_SUBSCRIBE, topic)
                    .onSuccess(allowed -> {
                        if (Boolean.TRUE.equals(allowed)) {
                            doDeliver.run();
                        } else {
                            log.debug("ACL denied delivery to {} on topic {}", session.getClientId(), topic);
                        }
                    })
                    .onFailure(err -> log.warn("ACL check failed for delivery to {} on topic {}: {}",
                            session.getClientId(), topic, err.getMessage()));
        } else {
            doDeliver.run();
        }
    }

    /**
     * Route a message to a client, potentially on another node
     */
    public Future<Void> routeToClient(String clientId, String topic, byte[] payload, int qos, boolean retain) {
        if (!clusterEnabled) {
            return deliverLocally(clientId, topic, payload, qos, retain);
        }

        // Check if client is on this node
        return sessionManager.getClientNode(clientId)
                .compose(optNode -> {
                    if (optNode.isEmpty()) {
                        log.debug("Client {} not found in cluster", clientId);
                        return Future.succeededFuture();
                    }

                    String targetNode = optNode.get();
                    if (targetNode.equals(nodeId)) {
                        return deliverLocally(clientId, topic, payload, qos, retain);
                    } else {
                        return forwardToNode(targetNode, clientId, topic, payload, qos, retain);
                    }
                });
    }

    /**
     * Deliver message locally
     */
    private Future<Void> deliverLocally(String clientId, String topic, byte[] payload, int qos, boolean retain) {
        return sessionManager.getSession(clientId)
                .compose(optSession -> {
                    if (optSession.isPresent()) {
                        ClientSession session = optSession.get();
                        if (session.isConnected() && session.getEndpoint() != null) {
                            deliverToClient(session, topic, payload, qos, retain);
                        }
                    }
                    return Future.succeededFuture();
                });
    }

    /**
     * Forward message to another node
     */
    private Future<Void> forwardToNode(String targetNode, String clientId, String topic,
            byte[] payload, int qos, boolean retain) {
        if (redisEnabled && redisClient != null && redisClient.api() != null) {
            // Use Redis PubSub for cross-JVM communication
            return forwardViaRedis(targetNode, clientId, topic, payload, qos, retain);
        } else {
            // Use Vert.x Event Bus (only works in clustered Vert.x mode)
            return forwardViaEventBus(targetNode, clientId, topic, payload, qos, retain);
        }
    }

    /**
     * Forward via Redis PubSub
     */
    private Future<Void> forwardViaRedis(String targetNode, String clientId, String topic,
            byte[] payload, int qos, boolean retain) {
        RedisAPI redis = redisClient != null ? redisClient.api() : null;
        if (redis == null) {
            return Future.failedFuture("Redis client not connected");
        }
        try {
            Map<String, Object> message = new HashMap<>();
            message.put("clientId", clientId);
            message.put("topic", topic);
            message.put("payload", Base64.getEncoder().encodeToString(payload));
            message.put("qos", qos);
            message.put("retain", retain);
            message.put("sourceNode", nodeId);

            String json = objectMapper.writeValueAsString(message);
            String channel = NODE_PUBLISH_PREFIX + targetNode;

            return redis.publish(channel, json)
                    .onSuccess(v -> log.debug("Published to Redis channel {}: clientId={}", channel, clientId))
                    .onFailure(err -> log.error("Failed to publish to Redis", err))
                    .mapEmpty();
        } catch (Exception e) {
            return Future.failedFuture(e);
        }
    }

    /**
     * Forward via Vert.x Event Bus
     */
    private Future<Void> forwardViaEventBus(String targetNode, String clientId, String topic,
            byte[] payload, int qos, boolean retain) {
        JsonObject message = new JsonObject()
                .put("clientId", clientId)
                .put("topic", topic)
                .put("payload", payload)
                .put("qos", qos)
                .put("retain", retain)
                .put("sourceNode", nodeId);

        DeliveryOptions options = new DeliveryOptions().setSendTimeout(5000);
        vertx.eventBus().publish(EVENT_BUS_PREFIX + targetNode, message, options);

        log.debug("Forwarded via Event Bus to node {}: clientId={}", targetNode, clientId);
        return Future.succeededFuture();
    }

    /**
     * Broadcast a message to all nodes (for topic-based routing)
     */
    public Future<Void> broadcastToCluster(String topic, byte[] payload, int qos, boolean retain,
            String excludeClientId) {
        if (!clusterEnabled) {
            return Future.succeededFuture();
        }

        if (redisEnabled && redisClient != null && redisClient.api() != null) {
            return broadcastViaRedis(topic, payload, qos, retain, excludeClientId);
        } else {
            broadcastViaEventBus(topic, payload, qos, retain, excludeClientId);
            return Future.succeededFuture();
        }
    }

    /**
     * Broadcast via Redis PubSub
     */
    private Future<Void> broadcastViaRedis(String topic, byte[] payload, int qos, boolean retain,
            String excludeClientId) {
        RedisAPI redis = redisClient != null ? redisClient.api() : null;
        if (redis == null) {
            return Future.failedFuture("Redis client not connected");
        }
        try {
            Map<String, Object> message = new HashMap<>();
            message.put("topic", topic);
            message.put("payload", Base64.getEncoder().encodeToString(payload));
            message.put("qos", qos);
            message.put("retain", retain);
            message.put("excludeClientId", excludeClientId);
            message.put("sourceNode", nodeId);

            String json = objectMapper.writeValueAsString(message);

            return redis.publish(CLUSTER_PUBLISH_CHANNEL, json)
                    .onSuccess(v -> log.debug("Broadcast to cluster channel: topic={}", topic))
                    .onFailure(err -> log.error("Failed to broadcast to Redis", err))
                    .mapEmpty();
        } catch (Exception e) {
            return Future.failedFuture(e);
        }
    }

    /**
     * Broadcast via Event Bus
     */
    private void broadcastViaEventBus(String topic, byte[] payload, int qos, boolean retain, String excludeClientId) {
        JsonObject message = new JsonObject()
                .put("topic", topic)
                .put("payload", payload)
                .put("qos", qos)
                .put("retain", retain)
                .put("excludeClientId", excludeClientId)
                .put("sourceNode", nodeId);

        vertx.eventBus().publish("dynamq.cluster.broadcast", message);
        log.debug("Broadcast via Event Bus: topic={}", topic);
    }

    /**
     * Get current node ID
     */
    public String getNodeId() {
        return nodeId;
    }

    /**
     * Check if cluster mode is enabled
     */
    public boolean isClusterEnabled() {
        return clusterEnabled;
    }

    /**
     * Stop the router and cleanup resources
     */
    public void stop() {
        for (MessageConsumer<?> consumer : eventBusConsumers) {
            consumer.unregister();
        }
        eventBusConsumers.clear();

        if (pubsubConnection != null) {
            pubsubConnection.close();
            pubsubConnection = null;
        }
        log.info("Cluster message router stopped");
    }
}
