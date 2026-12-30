package org.dynabot.kafka;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;
import io.vertx.kafka.client.producer.KafkaProducer;
import io.vertx.kafka.client.producer.KafkaProducerRecord;
import lombok.extern.slf4j.Slf4j;
import org.dynabot.config.AppConfig;
import org.dynabot.metrics.MetricsVerticle;
import org.dynabot.routing.DataRoute;
import org.dynabot.routing.RouteManager;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Kafka publisher for forwarding MQTT messages to Kafka topics.
 * Uses RouteManager to determine which messages should be forwarded and to
 * which Kafka topics.
 */
@Slf4j
public class KafkaPublisher {

    private final Vertx vertx;
    private final AppConfig config;
    private final KafkaProducer<String, String> producer;
    private final String topicPrefix;
    private final RouteManager routeManager;
    private final AtomicLong backpressureRejectedCount = new AtomicLong(0);

    public KafkaPublisher(Vertx vertx, AppConfig config) {
        this(vertx, config, null);
    }

    public KafkaPublisher(Vertx vertx, AppConfig config, RouteManager routeManager) {
        this(vertx, config, routeManager, KafkaProducer.create(vertx, buildProducerConfig(config)));
    }

    /**
     * Package-private constructor for unit/integration testing with an injected KafkaProducer.
     */
    KafkaPublisher(Vertx vertx, AppConfig config, RouteManager routeManager,
            KafkaProducer<String, String> producer) {
        this.vertx = vertx;
        this.config = config;
        this.topicPrefix = config.getKafkaTopicPrefix();
        this.routeManager = routeManager;
        this.producer = producer;

        log.info("Kafka publisher initialized: bootstrap={}, topicPrefix={}, acks={}, idempotence={}, routeManager={}",
                config.getKafkaBootstrapServers(), topicPrefix,
                config.getKafkaProducerAcks(), config.isKafkaProducerEnableIdempotence(),
                routeManager != null ? "enabled" : "disabled");
    }

    /**
     * Build Kafka producer configuration with durable, idempotent defaults.
     */
    public static Map<String, String> buildProducerConfig(AppConfig config) {
        Map<String, String> producerConfig = new HashMap<>();
        producerConfig.put("bootstrap.servers", config.getKafkaBootstrapServers());
        producerConfig.put("key.serializer", "org.apache.kafka.common.serialization.StringSerializer");
        producerConfig.put("value.serializer", "org.apache.kafka.common.serialization.StringSerializer");

        boolean idempotent = config.isKafkaProducerEnableIdempotence();
        String acks = config.getKafkaProducerAcks();
        int retries = config.getKafkaProducerRetries();
        int maxInFlight = config.getKafkaProducerMaxInFlightRequests();

        if (idempotent) {
            if (!"all".equals(acks) && !"-1".equals(acks)) {
                acks = "all";
            }
            if (retries <= 0) {
                retries = 3;
            }
            if (maxInFlight > 5) {
                maxInFlight = 5;
            }
        }

        producerConfig.put("acks", acks);
        producerConfig.put("enable.idempotence", String.valueOf(idempotent));
        producerConfig.put("max.in.flight.requests.per.connection", String.valueOf(maxInFlight));
        producerConfig.put("retries", String.valueOf(retries));
        producerConfig.put("batch.size", String.valueOf(config.getKafkaProducerBatchSize()));
        producerConfig.put("linger.ms", String.valueOf(config.getKafkaProducerLingerMs()));
        return producerConfig;
    }

    /**
     * Publish an MQTT message to Kafka if a matching route is found.
     * Enforces non-blocking bounded backpressure when the Kafka producer write queue is full.
     *
     * @param clientId  Source client ID
     * @param mqttTopic MQTT topic
     * @param payload   Message payload
     * @return Future completing when publish is done
     */
    public Future<Void> publish(String clientId, String mqttTopic, Buffer payload) {
        // Check if there's a matching route
        DataRoute route = null;
        if (routeManager != null) {
            route = routeManager.findMatchingRoute(mqttTopic);
            if (route == null) {
                // No matching route - do not forward to Kafka
                log.trace("No matching route for topic: {}, skipping Kafka", mqttTopic);
                return Future.succeededFuture();
            }
            if (!route.isEnabled()) {
                log.trace("Route disabled for topic: {}, skipping Kafka", mqttTopic);
                return Future.succeededFuture();
            }
        }

        // Enforce non-blocking bounded backpressure when producer buffer is saturated
        if (producer.writeQueueFull()) {
            long rejected = backpressureRejectedCount.incrementAndGet();
            MetricsVerticle.incrementKafkaFailed();
            MetricsVerticle.incrementKafkaBackpressureRejected();
            if (rejected == 1 || rejected % 100 == 0) {
                log.warn("Kafka producer write queue full - rejecting message for topic={} (total rejected={})",
                        mqttTopic, rejected);
            }
            return Future.failedFuture("Kafka producer write queue full (backpressure)");
        }

        // Determine Kafka topic
        String kafkaTopic = route != null ? route.getKafkaTopic() : getDefaultKafkaTopic(mqttTopic);

        // Create message envelope
        JsonObject envelope = new JsonObject()
                .put("clientId", clientId)
                .put("topic", mqttTopic)
                .put("payload", payload.getBytes())
                .put("timestamp", Instant.now().toEpochMilli());

        // Create Kafka record with MQTT topic as key (for partitioning)
        KafkaProducerRecord<String, String> record = KafkaProducerRecord.create(
                kafkaTopic,
                mqttTopic, // key
                envelope.encode() // value
        );

        long startNanos = System.nanoTime();
        return producer.send(record)
                .onSuccess(metadata -> {
                    MetricsVerticle.recordKafkaPublishLatency(System.nanoTime() - startNanos);
                    MetricsVerticle.incrementKafkaSuccess();
                    log.debug("Published to Kafka: topic={}, partition={}, offset={}",
                            kafkaTopic, metadata.getPartition(), metadata.getOffset());
                })
                .onFailure(err -> {
                    MetricsVerticle.recordKafkaPublishLatency(System.nanoTime() - startNanos);
                    MetricsVerticle.incrementKafkaFailed();
                    log.error("Failed to publish to Kafka: topic={}, error={}",
                            kafkaTopic, err.getMessage());
                })
                .mapEmpty();
    }

    /**
     * Get the number of messages rejected due to producer write queue backpressure.
     */
    public long getBackpressureRejectedCount() {
        return backpressureRejectedCount.get();
    }

    /**
     * Default Kafka topic mapping when no RouteManager is provided
     * This is used for backward compatibility
     */
    private String getDefaultKafkaTopic(String mqttTopic) {
        // Extract top-level category from MQTT topic
        // e.g., "devices/sensor1/telemetry" -> "dynamq.telemetry"
        String[] parts = mqttTopic.split("/");

        if (parts.length >= 3) {
            // Use third level as category (common pattern: devices/{id}/{type})
            return topicPrefix + parts[parts.length - 1];
        } else if (parts.length >= 1) {
            return topicPrefix + parts[0];
        } else {
            return topicPrefix + "messages";
        }
    }

    /**
     * Flush pending records and close the Kafka producer cleanly.
     */
    public Future<Void> close() {
        return producer.flush()
                .recover(err -> {
                    log.warn("Error flushing Kafka producer during shutdown: {}", err.getMessage());
                    return Future.succeededFuture();
                })
                .compose(v -> producer.close());
    }
}
