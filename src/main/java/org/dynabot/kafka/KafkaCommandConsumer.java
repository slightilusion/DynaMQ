package org.dynabot.kafka;

import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;
import io.vertx.kafka.client.common.TopicPartition;
import io.vertx.kafka.client.consumer.KafkaConsumer;
import io.vertx.kafka.client.consumer.KafkaConsumerRecord;
import io.vertx.kafka.client.consumer.OffsetAndMetadata;
import lombok.extern.slf4j.Slf4j;
import org.dynabot.acl.AclProvider;
import org.dynabot.cluster.ClusterMessageRouter;
import org.dynabot.config.AppConfig;
import org.dynabot.metrics.MetricsVerticle;
import org.dynabot.mqtt.delivery.OutboundMessageDelivery;
import org.dynabot.mqtt.handler.PublishHandler;
import org.dynabot.session.ClientSession;
import org.dynabot.session.SessionManager;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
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
    static final int DEFAULT_MAX_IN_FLIGHT_RECORDS = 256;

    private final Vertx vertx;
    private final AppConfig config;
    private final SessionManager sessionManager;
    private final ClusterMessageRouter clusterRouter;
    private final AclProvider aclProvider;
    private final OutboundMessageDelivery outboundDelivery;
    private final KafkaConsumer<String, String> consumer;
    private final int maxInFlightRecords;
    private final int resumeInFlightThreshold;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicLong commandsReceived = new AtomicLong(0);
    private final AtomicLong commandsDelivered = new AtomicLong(0);
    private final AtomicLong commandsFailed = new AtomicLong(0);
    private final AtomicInteger inFlightRecords = new AtomicInteger(0);
    private final AtomicBoolean consumerPaused = new AtomicBoolean(false);
    private final ConcurrentHashMap<TopicPartition, PartitionOffsetState> partitionStates = new ConcurrentHashMap<>();

    public KafkaCommandConsumer(Vertx vertx, AppConfig config, SessionManager sessionManager) {
        this(vertx, config, sessionManager, null, null, new OutboundMessageDelivery(sessionManager, config),
                createConsumer(vertx, config), DEFAULT_MAX_IN_FLIGHT_RECORDS);
    }

    public static KafkaCommandConsumer create(Vertx vertx, AppConfig config, SessionManager sessionManager,
            ClusterMessageRouter clusterRouter) {
        return create(vertx, config, sessionManager, clusterRouter, null);
    }

    public static KafkaCommandConsumer create(Vertx vertx, AppConfig config, SessionManager sessionManager,
            ClusterMessageRouter clusterRouter, AclProvider aclProvider) {
        return new KafkaCommandConsumer(vertx, config, sessionManager, clusterRouter, aclProvider,
                new OutboundMessageDelivery(sessionManager, config),
                createConsumer(vertx, config), DEFAULT_MAX_IN_FLIGHT_RECORDS);
    }

    /**
     * Package-private constructor for unit/integration testing with an injected KafkaConsumer.
     */
    KafkaCommandConsumer(Vertx vertx, AppConfig config, SessionManager sessionManager,
            KafkaConsumer<String, String> consumer) {
        this(vertx, config, sessionManager, null, null, new OutboundMessageDelivery(sessionManager, config),
                consumer, DEFAULT_MAX_IN_FLIGHT_RECORDS);
    }

    KafkaCommandConsumer(Vertx vertx, AppConfig config, SessionManager sessionManager,
            OutboundMessageDelivery outboundDelivery, KafkaConsumer<String, String> consumer) {
        this(vertx, config, sessionManager, null, null, outboundDelivery, consumer, DEFAULT_MAX_IN_FLIGHT_RECORDS);
    }

    KafkaCommandConsumer(Vertx vertx, AppConfig config, SessionManager sessionManager,
            ClusterMessageRouter clusterRouter,
            OutboundMessageDelivery outboundDelivery, KafkaConsumer<String, String> consumer) {
        this(vertx, config, sessionManager, clusterRouter, null, outboundDelivery, consumer,
                DEFAULT_MAX_IN_FLIGHT_RECORDS);
    }

    KafkaCommandConsumer(Vertx vertx, AppConfig config, SessionManager sessionManager,
            ClusterMessageRouter clusterRouter, AclProvider aclProvider,
            OutboundMessageDelivery outboundDelivery, KafkaConsumer<String, String> consumer) {
        this(vertx, config, sessionManager, clusterRouter, aclProvider, outboundDelivery, consumer,
                DEFAULT_MAX_IN_FLIGHT_RECORDS);
    }

    KafkaCommandConsumer(Vertx vertx, AppConfig config, SessionManager sessionManager,
            ClusterMessageRouter clusterRouter, AclProvider aclProvider,
            OutboundMessageDelivery outboundDelivery, KafkaConsumer<String, String> consumer,
            int maxInFlightRecords) {
        this.vertx = vertx;
        this.config = config;
        this.sessionManager = sessionManager;
        this.clusterRouter = clusterRouter;
        this.aclProvider = aclProvider;
        this.outboundDelivery = outboundDelivery != null
                ? outboundDelivery
                : new OutboundMessageDelivery(sessionManager, config);
        this.consumer = consumer;
        this.maxInFlightRecords = Math.max(1, maxInFlightRecords);
        this.resumeInFlightThreshold = Math.max(0, this.maxInFlightRecords / 2);

        log.info("Kafka command consumer initialized: bootstrap={}, groupId={}, autoCommit={}",
                config.getKafkaBootstrapServers(), config.getKafkaConsumerGroupId(),
                config.isKafkaConsumerEnableAutoCommit());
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
        partitionStates.clear();
        inFlightRecords.set(0);
        consumerPaused.set(false);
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

    public AclProvider getAclProvider() {
        return aclProvider;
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
        onRecordReceived(record);

        log.debug("Received Kafka message: topic={}, partition={}, offset={}, key={}",
                record.topic(), record.partition(), record.offset(), record.key());

        try {
            String rawValue = record.value();
            if (rawValue == null || rawValue.isEmpty()) {
                failValidation(record, "Invalid command message, empty payload");
                return;
            }

            JsonObject message = new JsonObject(rawValue);
            String clientId = message.getString("clientId");
            String mqttTopic = message.getString("topic");
            String payloadBase64 = message.getString("payload");

            if (clientId == null || clientId.isEmpty() || mqttTopic == null || mqttTopic.isEmpty()) {
                failValidation(record, "Invalid command message, missing clientId or topic");
                return;
            }

            if (!PublishHandler.isValidPublishTopic(mqttTopic)) {
                failValidation(record, "Invalid MQTT publish topic in command message: " + mqttTopic);
                return;
            }

            Integer qos = parseAndValidateQos(message);
            if (qos == null) {
                failValidation(record, "Invalid QoS in command message: " + message.getValue("qos"));
                return;
            }

            // Decode payload
            byte[] payloadBytes;
            if (payloadBase64 != null) {
                try {
                    payloadBytes = Base64.getDecoder().decode(payloadBase64);
                } catch (IllegalArgumentException e) {
                    // Not base64 encoded, treat as plain text
                    payloadBytes = payloadBase64.getBytes(StandardCharsets.UTF_8);
                }
            } else {
                payloadBytes = new byte[0];
            }

            int maxMessageSize = config.getMaxMessageSize();
            if (maxMessageSize > 0 && payloadBytes.length > maxMessageSize) {
                failValidation(record, "Command payload size " + payloadBytes.length
                        + " exceeds maxMessageSize " + maxMessageSize
                        + " for client " + clientId + " on topic " + mqttTopic);
                return;
            }

            Buffer payload = Buffer.buffer(payloadBytes);

            // Deliver to client and commit offset only on terminal outcome
            deliverToClient(clientId, mqttTopic, payload, qos)
                    .onComplete(ar -> onRecordCompleted(record, ar.succeeded()));

        } catch (Exception e) {
            commandsFailed.incrementAndGet();
            MetricsVerticle.incrementKafkaCommandsFailed();
            log.error("Failed to process Kafka message: {}", e.getMessage(), e);
            onRecordCompleted(record, true);
        }
    }

    private Integer parseAndValidateQos(JsonObject message) {
        if (!message.containsKey("qos")) {
            return 1;
        }
        Object rawQos = message.getValue("qos");
        if (!(rawQos instanceof Integer || rawQos instanceof Long || rawQos instanceof Short
                || rawQos instanceof Byte)) {
            return null;
        }
        long qosValue = ((Number) rawQos).longValue();
        if (qosValue < 0 || qosValue > 2) {
            return null;
        }
        return (int) qosValue;
    }

    private void failValidation(KafkaConsumerRecord<String, String> record, String reason) {
        commandsFailed.incrementAndGet();
        MetricsVerticle.incrementKafkaCommandsFailed();
        log.warn("{}: topic={}, partition={}, offset={}",
                reason, record.topic(), record.partition(), record.offset());
        onRecordCompleted(record, true);
    }

    /**
     * Deliver a command message to a specific MQTT client.
     * Returns a succeeded Future for terminal outcomes (delivered, routed, offline, or ACL denied)
     * and a failed Future for transient errors (session/ACL lookup or cluster routing failure).
     */
    private Future<Void> deliverToClient(String clientId, String topic, Buffer payload, int qos) {
        return sessionManager.getSession(clientId)
                .recover(err -> {
                    commandsFailed.incrementAndGet();
                    MetricsVerticle.incrementKafkaCommandsFailed();
                    log.error("Failed to get session for client {}: {}", clientId, err.getMessage());
                    return Future.failedFuture(err);
                })
                .compose(optSession -> {
                    if (optSession.isPresent()) {
                        ClientSession session = optSession.get();

                        if (session.isConnected() && session.getEndpoint() != null) {
                            return checkLocalDeliveryAcl(session, topic)
                                    .compose(allowed -> {
                                        if (!Boolean.TRUE.equals(allowed)) {
                                            commandsFailed.incrementAndGet();
                                            MetricsVerticle.incrementKafkaCommandsFailed();
                                            log.warn("ACL denied local Kafka command delivery to {} on topic {}",
                                                    clientId, topic);
                                            return Future.succeededFuture();
                                        }
                                        return deliverOnSessionContext(session, clientId, topic, payload, qos);
                                    });
                        } else {
                            log.debug("Client {} endpoint not on consumer instance, routing via cluster/Event Bus",
                                    clientId);
                            return routeViaEventBus(clientId, topic, payload, qos);
                        }
                    } else {
                        log.debug("Session not found in consumer SessionManager for {}, routing via cluster/Event Bus",
                                clientId);
                        return routeViaEventBus(clientId, topic, payload, qos);
                    }
                });
    }

    private Future<Boolean> checkLocalDeliveryAcl(ClientSession session, String topic) {
        if (!config.isAclEnabled()) {
            return Future.succeededFuture(true);
        }
        if (aclProvider == null) {
            log.warn("ACL is enabled but no AclProvider is configured; failing closed for client {} on topic {}",
                    session.getClientId(), topic);
            return Future.succeededFuture(false);
        }
        try {
            Future<Boolean> permissionFuture = aclProvider.checkPermission(
                    session.getClientId(), session.getUsername(), AclProvider.ACTION_SUBSCRIBE, topic);
            if (permissionFuture == null) {
                log.warn("AclProvider returned null Future for client {} on topic {}; failing closed",
                        session.getClientId(), topic);
                return Future.succeededFuture(false);
            }
            return permissionFuture
                    .map(Boolean.TRUE::equals)
                    .recover(err -> {
                        commandsFailed.incrementAndGet();
                        MetricsVerticle.incrementKafkaCommandsFailed();
                        log.error("ACL check failed for local Kafka command delivery to {} on topic {}: {}",
                                session.getClientId(), topic, err.getMessage());
                        return Future.failedFuture(err);
                    });
        } catch (Exception e) {
            commandsFailed.incrementAndGet();
            MetricsVerticle.incrementKafkaCommandsFailed();
            log.error("ACL check threw exception for local Kafka command delivery to {} on topic {}: {}",
                    session.getClientId(), topic, e.getMessage());
            return Future.failedFuture(e);
        }
    }

    private Future<Void> deliverOnSessionContext(ClientSession session, String clientId, String topic,
            Buffer payload, int qos) {
        Promise<Void> promise = Promise.promise();
        session.runOnContext(() -> {
            try {
                if (outboundDelivery.deliver(session, topic, payload, qos, false,
                        MetricsVerticle::incrementMessagesSent)) {
                    commandsDelivered.incrementAndGet();
                    log.info("Delivered command to {}: topic={}, qos={}, size={}",
                            clientId, topic, qos, payload.length());
                }
                promise.complete();
            } catch (Exception e) {
                commandsFailed.incrementAndGet();
                MetricsVerticle.incrementKafkaCommandsFailed();
                log.error("Failed to deliver command to {}: {}", clientId, e.getMessage(), e);
                promise.fail(e);
            }
        });
        return promise.future();
    }

    /**
     * Route message via ClusterMessageRouter (for cross-node Redis/Event Bus delivery)
     * or Vert.x Event Bus for local/clustered delivery.
     */
    private Future<Void> routeViaEventBus(String clientId, String topic, Buffer payload, int qos) {
        return sessionManager.getClientNode(clientId)
                .recover(err -> {
                    commandsFailed.incrementAndGet();
                    MetricsVerticle.incrementKafkaCommandsFailed();
                    log.error("Failed to resolve target node for client {}: {}", clientId, err.getMessage());
                    return Future.failedFuture(err);
                })
                .compose(optNode -> {
                    String targetNode = optNode.orElse(!config.isRedisEnabled() ? config.getNodeName() : null);
                    if (targetNode != null) {
                        if (clusterRouter != null && !config.getNodeName().equals(targetNode)) {
                            return clusterRouter.routeToClient(clientId, topic, payload.getBytes(), qos, false)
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
                        }

                        JsonObject message = new JsonObject()
                                .put("clientId", clientId)
                                .put("topic", topic)
                                .put("payload", payload.getBytes())
                                .put("qos", qos);

                        vertx.eventBus().publish("mqtt.deliver." + targetNode, message);
                        commandsDelivered.incrementAndGet();
                        log.debug("Routed command via Event Bus to node: {}", targetNode);
                        return Future.succeededFuture();
                    } else {
                        log.warn("Client {} is not connected to any node", clientId);
                        return Future.succeededFuture();
                    }
                });
    }

    private void onRecordReceived(KafkaConsumerRecord<String, String> record) {
        int currentInFlight = inFlightRecords.incrementAndGet();
        if (consumer != null && currentInFlight >= maxInFlightRecords && consumerPaused.compareAndSet(false, true)) {
            log.debug("Pausing Kafka consumer due to in-flight limit ({}/{})", currentInFlight, maxInFlightRecords);
            consumer.pause();
        }

        if (!config.isKafkaConsumerEnableAutoCommit() && record.topic() != null) {
            TopicPartition tp = new TopicPartition(record.topic(), record.partition());
            PartitionOffsetState state = partitionStates.computeIfAbsent(tp, k -> new PartitionOffsetState());
            state.markInFlight(record.offset());
        }
    }

    private void onRecordCompleted(KafkaConsumerRecord<String, String> record, boolean terminal) {
        int remainingInFlight = inFlightRecords.updateAndGet(v -> Math.max(0, v - 1));
        if (consumer != null && remainingInFlight <= resumeInFlightThreshold
                && consumerPaused.compareAndSet(true, false)) {
            log.debug("Resuming Kafka consumer (in-flight={}/{})", remainingInFlight, maxInFlightRecords);
            consumer.resume();
        }

        if (config.isKafkaConsumerEnableAutoCommit() || record.topic() == null) {
            return;
        }

        TopicPartition tp = new TopicPartition(record.topic(), record.partition());
        PartitionOffsetState state = partitionStates.get(tp);
        if (state == null) {
            return;
        }

        Long highestContiguousOffset;
        if (terminal) {
            highestContiguousOffset = state.markTerminalAndAdvance(record.offset());
        } else {
            state.markTransientFailure(record.offset());
            highestContiguousOffset = null;
        }

        if (highestContiguousOffset != null && consumer != null && !closed.get()) {
            long nextOffset = highestContiguousOffset + 1L;
            Map<TopicPartition, OffsetAndMetadata> commitMap = Collections.singletonMap(
                    tp, new OffsetAndMetadata(nextOffset, ""));
            Future<Map<TopicPartition, OffsetAndMetadata>> commitFuture = consumer.commit(commitMap);
            if (commitFuture != null) {
                commitFuture.onFailure(err -> log.warn(
                        "Failed to commit Kafka offset {} for {}: {}", nextOffset, tp, err.getMessage()));
            }
        }
    }

    private enum OffsetStatus {
        IN_FLIGHT,
        TERMINAL,
        TRANSIENT_FAILED
    }

    private static final class PartitionOffsetState {
        private final TreeMap<Long, OffsetStatus> offsets = new TreeMap<>();

        synchronized void markInFlight(long offset) {
            offsets.put(offset, OffsetStatus.IN_FLIGHT);
        }

        synchronized void markTransientFailure(long offset) {
            offsets.put(offset, OffsetStatus.TRANSIENT_FAILED);
        }

        synchronized Long markTerminalAndAdvance(long offset) {
            offsets.put(offset, OffsetStatus.TERMINAL);
            Long highestContiguous = null;
            Iterator<Map.Entry<Long, OffsetStatus>> it = offsets.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<Long, OffsetStatus> entry = it.next();
                if (entry.getValue() == OffsetStatus.TERMINAL) {
                    highestContiguous = entry.getKey();
                    it.remove();
                } else {
                    break;
                }
            }
            return highestContiguous;
        }
    }
}
