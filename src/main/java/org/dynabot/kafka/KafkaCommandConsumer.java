package org.dynabot.kafka;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;
import io.vertx.kafka.client.consumer.KafkaConsumer;
import io.vertx.kafka.client.consumer.KafkaConsumerRecord;
import lombok.extern.slf4j.Slf4j;
import org.dynabot.cluster.ClusterMessageRouter;
import org.dynabot.config.AppConfig;
import org.dynabot.metrics.MetricsVerticle;
import org.dynabot.mqtt.delivery.OutboundMessageDelivery;
import org.dynabot.session.ClientSession;
import org.dynabot.session.SessionManager;

import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Kafka consumer for receiving commands from Kafka and delivering to MQTT
 * clients.
 * Listens to command topics and routes messages to connected devices locally
 * or across the cluster.
 */
@Slf4j
public class KafkaCommandConsumer {

    private static final String COMMAND_TOPIC = "dynamq.commands";

    private final Vertx vertx;
    private final AppConfig config;
    private final SessionManager sessionManager;
    private final ClusterMessageRouter clusterRouter;
    private final OutboundMessageDelivery outboundDelivery;
    private final KafkaConsumer<String, String> consumer;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicLong commandsReceived = new AtomicLong(0);
    private final AtomicLong commandsDelivered = new AtomicLong(0);
    private final AtomicLong commandsFailed = new AtomicLong(0);

    public KafkaCommandConsumer(Vertx vertx, AppConfig config, SessionManager sessionManager) {
        this(vertx, config, sessionManager, null, new OutboundMessageDelivery(sessionManager, config),
                createConsumer(vertx, config));
    }

    public static KafkaCommandConsumer create(Vertx vertx, AppConfig config, SessionManager sessionManager,
            ClusterMessageRouter clusterRouter) {
        return new KafkaCommandConsumer(vertx, config, sessionManager, clusterRouter,
                new OutboundMessageDelivery(sessionManager, config),
                createConsumer(vertx, config));
    }

    /**
     * Package-private constructor for unit/integration testing with an injected KafkaConsumer.
     */
    KafkaCommandConsumer(Vertx vertx, AppConfig config, SessionManager sessionManager,
            KafkaConsumer<String, String> consumer) {
        this(vertx, config, sessionManager, null, new OutboundMessageDelivery(sessionManager, config), consumer);
    }

    KafkaCommandConsumer(Vertx vertx, AppConfig config, SessionManager sessionManager,
            OutboundMessageDelivery outboundDelivery, KafkaConsumer<String, String> consumer) {
        this(vertx, config, sessionManager, null, outboundDelivery, consumer);
    }

    KafkaCommandConsumer(Vertx vertx, AppConfig config, SessionManager sessionManager,
            ClusterMessageRouter clusterRouter,
            OutboundMessageDelivery outboundDelivery, KafkaConsumer<String, String> consumer) {
        this.vertx = vertx;
        this.config = config;
        this.sessionManager = sessionManager;
        this.clusterRouter = clusterRouter;
        this.outboundDelivery = outboundDelivery != null
                ? outboundDelivery
                : new OutboundMessageDelivery(sessionManager, config);
        this.consumer = consumer;

        log.info("Kafka command consumer initialized: bootstrap={}, groupId={}",
                config.getKafkaBootstrapServers(), config.getKafkaConsumerGroupId());
    }

    private static KafkaConsumer<String, String> createConsumer(Vertx vertx, AppConfig config) {
        Map<String, String> consumerConfig = new HashMap<>();
        consumerConfig.put("bootstrap.servers", config.getKafkaBootstrapServers());
        consumerConfig.put("key.deserializer", "org.apache.kafka.common.serialization.StringDeserializer");
        consumerConfig.put("value.deserializer", "org.apache.kafka.common.serialization.StringDeserializer");
        consumerConfig.put("group.id", config.getKafkaConsumerGroupId());
        consumerConfig.put("auto.offset.reset", config.getKafkaConsumerAutoOffsetReset());
        consumerConfig.put("enable.auto.commit", String.valueOf(config.isKafkaConsumerEnableAutoCommit()));

        return KafkaConsumer.create(vertx, consumerConfig);
    }

    /**
     * Start consuming commands from Kafka (idempotent).
     */
    public Future<Void> start() {
        if (closed.get()) {
            return Future.failedFuture("KafkaCommandConsumer is already closed");
        }
        if (consumer == null) {
            return Future.failedFuture("KafkaConsumer is not initialized");
        }
        if (!running.compareAndSet(false, true)) {
            return Future.succeededFuture();
        }

        // Set up message handler
        consumer.handler(this::handleMessage);

        // Set up error handler
        consumer.exceptionHandler(err -> {
            log.error("Kafka consumer error: {}", err.getMessage());
        });

        // Subscribe to command topics (deduplicated via HashSet)
        Set<String> topics = new HashSet<>();
        topics.add(COMMAND_TOPIC);
        if (config.getKafkaTopicPrefix() != null && !config.getKafkaTopicPrefix().isEmpty()) {
            topics.add(config.getKafkaTopicPrefix() + "commands");
        }

        return consumer.subscribe(topics)
                .onSuccess(v -> log.info("Subscribed to Kafka command topics: {}", topics))
                .onFailure(err -> {
                    running.set(false);
                    log.error("Failed to subscribe to Kafka topics: {}", err.getMessage());
                });
    }

    /**
     * Stop the consumer cleanly (idempotent and null-safe).
     */
    public Future<Void> stop() {
        if (!closed.compareAndSet(false, true)) {
            return Future.succeededFuture();
        }
        running.set(false);
        if (consumer == null) {
            return Future.succeededFuture();
        }
        return consumer.close()
                .onSuccess(v -> log.info("Kafka command consumer stopped"))
                .onFailure(err -> log.warn("Error closing Kafka command consumer: {}", err.getMessage()));
    }

    public boolean isRunning() {
        return running.get() && !closed.get();
    }

    public long getCommandsReceived() {
        return commandsReceived.get();
    }

    public long getCommandsDelivered() {
        return commandsDelivered.get();
    }

    public long getCommandsFailed() {
        return commandsFailed.get();
    }

    /**
     * Handle incoming Kafka message
     */
    void handleMessage(KafkaConsumerRecord<String, String> record) {
        if (record == null) {
            return;
        }
        commandsReceived.incrementAndGet();
        MetricsVerticle.incrementKafkaCommandsReceived();

        log.debug("Received Kafka message: topic={}, partition={}, offset={}, key={}",
                record.topic(), record.partition(), record.offset(), record.key());

        try {
            JsonObject message = new JsonObject(record.value());
            String clientId = message.getString("clientId");
            String mqttTopic = message.getString("topic");
            String payloadBase64 = message.getString("payload");
            Integer qos = message.getInteger("qos", 1);

            if (clientId == null || clientId.isEmpty() || mqttTopic == null || mqttTopic.isEmpty()) {
                commandsFailed.incrementAndGet();
                MetricsVerticle.incrementKafkaCommandsFailed();
                log.warn("Invalid command message, missing clientId or topic: {}", record.value());
                return;
            }

            // Decode payload
            byte[] payloadBytes;
            if (payloadBase64 != null) {
                try {
                    payloadBytes = Base64.getDecoder().decode(payloadBase64);
                } catch (IllegalArgumentException e) {
                    // Not base64 encoded, treat as plain text
                    payloadBytes = payloadBase64.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                }
            } else {
                payloadBytes = new byte[0];
            }

            Buffer payload = Buffer.buffer(payloadBytes);

            // Deliver to client
            deliverToClient(clientId, mqttTopic, payload, qos);

        } catch (Exception e) {
            commandsFailed.incrementAndGet();
            MetricsVerticle.incrementKafkaCommandsFailed();
            log.error("Failed to process Kafka message: {}", e.getMessage(), e);
        }
    }

    /**
     * Deliver a command message to a specific MQTT client
     */
    private void deliverToClient(String clientId, String topic, Buffer payload, int qos) {
        sessionManager.getSession(clientId)
                .onSuccess(optSession -> {
                    if (optSession.isPresent()) {
                        ClientSession session = optSession.get();

                        if (session.isConnected() && session.getEndpoint() != null) {
                            session.runOnContext(() -> {
                                if (outboundDelivery.deliver(session, topic, payload, qos, false,
                                        MetricsVerticle::incrementMessagesSent)) {
                                    commandsDelivered.incrementAndGet();
                                    log.info("Delivered command to {}: topic={}, qos={}, size={}",
                                            clientId, topic, qos, payload.length());
                                }
                            });
                        } else {
                            log.debug("Client {} endpoint not on consumer instance, routing via cluster/Event Bus", clientId);
                            routeViaEventBus(clientId, topic, payload, qos);
                        }
                    } else {
                        log.debug("Session not found in consumer SessionManager for {}, routing via cluster/Event Bus", clientId);
                        routeViaEventBus(clientId, topic, payload, qos);
                    }
                })
                .onFailure(err -> {
                    commandsFailed.incrementAndGet();
                    MetricsVerticle.incrementKafkaCommandsFailed();
                    log.error("Failed to get session for client {}: {}", clientId, err.getMessage());
                });
    }

    /**
     * Route message via ClusterMessageRouter (for cross-node Redis/Event Bus delivery)
     * or Vert.x Event Bus for local/clustered delivery.
     */
    private void routeViaEventBus(String clientId, String topic, Buffer payload, int qos) {
        sessionManager.getClientNode(clientId)
                .onSuccess(optNode -> {
                    String targetNode = optNode.orElse(!config.isRedisEnabled() ? config.getNodeName() : null);
                    if (targetNode != null) {
                        if (clusterRouter != null && !config.getNodeName().equals(targetNode)) {
                            clusterRouter.routeToClient(clientId, topic, payload.getBytes(), qos, false)
                                    .onSuccess(v -> {
                                        commandsDelivered.incrementAndGet();
                                        log.debug("Routed command via ClusterMessageRouter to node: {}", targetNode);
                                    })
                                    .onFailure(err -> {
                                        commandsFailed.incrementAndGet();
                                        MetricsVerticle.incrementKafkaCommandsFailed();
                                        log.error("Failed to route command to node {} for client {}: {}",
                                                targetNode, clientId, err.getMessage());
                                    });
                            return;
                        }

                        JsonObject message = new JsonObject()
                                .put("clientId", clientId)
                                .put("topic", topic)
                                .put("payload", payload.getBytes())
                                .put("qos", qos);

                        vertx.eventBus().publish("mqtt.deliver." + targetNode, message);
                        commandsDelivered.incrementAndGet();
                        log.debug("Routed command via Event Bus to node: {}", targetNode);
                    } else {
                        log.warn("Client {} is not connected to any node", clientId);
                    }
                })
                .onFailure(err -> {
                    commandsFailed.incrementAndGet();
                    MetricsVerticle.incrementKafkaCommandsFailed();
                    log.error("Failed to resolve target node for client {}: {}", clientId, err.getMessage());
                });
    }
}
