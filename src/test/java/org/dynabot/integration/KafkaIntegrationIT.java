package org.dynabot.integration;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.dynabot.TestConfigs;
import org.dynabot.config.AppConfig;
import org.dynabot.kafka.KafkaCommandConsumer;
import org.dynabot.kafka.KafkaPublisher;
import org.dynabot.session.SessionManager;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Real-Kafka integration tests verifying:
 * <ul>
 *   <li>{@link KafkaPublisher} idempotent delivery with {@code acks=all}</li>
 *   <li>{@link KafkaCommandConsumer} message delivery, consumer group rebalancing, and offset commits</li>
 * </ul>
 */
@Testcontainers
class KafkaIntegrationIT {

    @Container
    static final KafkaContainer KAFKA = new KafkaContainer(
            DockerImageName.parse("apache/kafka-native:3.8.0"));

    private static Vertx vertx;

    @BeforeAll
    static void setUpClass() {
        vertx = Vertx.vertx();
    }

    @AfterAll
    static void tearDownClass() throws Exception {
        if (vertx != null) {
            vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        }
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(15, TimeUnit.SECONDS);
    }

    private AppConfig createKafkaConfig(String nodeName, String groupId, String topicPrefix) {
        return new AppConfig(TestConfigs.withTestSecurity(new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("cluster", new JsonObject()
                                .put("enabled", false)
                                .put("node-name", nodeName))
                        .put("redis", new JsonObject().put("enabled", false))
                        .put("kafka", new JsonObject()
                                .put("enabled", true)
                                .put("bootstrap-servers", KAFKA.getBootstrapServers())
                                .put("topic-prefix", topicPrefix)
                                .put("producer", new JsonObject()
                                        .put("acks", "all")
                                        .put("enable-idempotence", true)
                                        .put("max-in-flight-requests", 5)
                                        .put("retries", 3))
                                .put("consumer", new JsonObject()
                                        .put("enabled", true)
                                        .put("group-id", groupId)
                                        .put("auto-offset-reset", "earliest")
                                        .put("enable-auto-commit", false))))));
    }

    @Test
    void kafkaPublisherDeliversIdempotentMessagesWithAcksAll() throws Exception {
        String topicPrefix = "it-" + UUID.randomUUID().toString().substring(0, 8) + ".";
        String expectedKafkaTopic = topicPrefix + "telemetry";

        AppConfig config = createKafkaConfig("pub-node", "unused-group", topicPrefix);
        Map<String, String> producerProps = KafkaPublisher.buildProducerConfig(config);
        assertEquals("all", producerProps.get("acks"));
        assertEquals("true", producerProps.get("enable.idempotence"));

        KafkaPublisher publisher = new KafkaPublisher(vertx, config);
        try {
            for (int i = 0; i < 5; i++) {
                await(publisher.publish(
                        "device-" + i,
                        "devices/sensor-" + i + "/telemetry",
                        Buffer.buffer("temp=" + (20 + i))));
            }
        } finally {
            await(publisher.close());
        }

        // Consume directly from real Kafka to verify delivery, ordering, and envelope fields
        Properties consumerProps = new Properties();
        consumerProps.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
        consumerProps.put(ConsumerConfig.GROUP_ID_CONFIG, "verify-pub-" + UUID.randomUUID());
        consumerProps.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        consumerProps.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        consumerProps.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());

        List<ConsumerRecord<String, String>> received = new ArrayList<>();
        try (KafkaConsumer<String, String> verifyConsumer = new KafkaConsumer<>(consumerProps)) {
            verifyConsumer.subscribe(List.of(expectedKafkaTopic));
            long deadline = System.currentTimeMillis() + 15_000;
            while (received.size() < 5 && System.currentTimeMillis() < deadline) {
                ConsumerRecords<String, String> records = verifyConsumer.poll(Duration.ofMillis(250));
                for (ConsumerRecord<String, String> rec : records) {
                    received.add(rec);
                }
            }
        }

        assertEquals(5, received.size(), "All 5 published MQTT messages must be persisted in Kafka");
        for (int i = 0; i < 5; i++) {
            ConsumerRecord<String, String> rec = received.get(i);
            assertEquals("devices/sensor-" + i + "/telemetry", rec.key());
            JsonObject envelope = new JsonObject(rec.value());
            assertEquals("device-" + i, envelope.getString("clientId"));
            assertEquals("devices/sensor-" + i + "/telemetry", envelope.getString("topic"));
            assertEquals("temp=" + (20 + i), new String(envelope.getBinary("payload"), StandardCharsets.UTF_8));
            assertTrue(envelope.getLong("timestamp") > 0);
        }
    }

    @Test
    void kafkaCommandConsumerHandlesDeliveryGroupRebalanceAndOffsetCommits() throws Exception {
        String groupId = "dynamq-cmd-it-" + UUID.randomUUID().toString().substring(0, 8);
        String commandTopic = "dynamq.commands";

        // Ensure multi-partition command topic exists so two consumers in the same group rebalance partitions
        try (AdminClient admin = AdminClient.create(Map.of(
                AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers()))) {
            Set<String> existing = admin.listTopics().names().get(10, TimeUnit.SECONDS);
            if (!existing.contains(commandTopic)) {
                admin.createTopics(List.of(new NewTopic(commandTopic, 2, (short) 1)))
                        .all().get(10, TimeUnit.SECONDS);
            }
        }

        AppConfig node1Config = createKafkaConfig("cmd-node-1", groupId, "dynamq.");
        AppConfig node2Config = createKafkaConfig("cmd-node-2", groupId, "dynamq.");
        SessionManager node1Sessions = SessionManager.create(vertx, node1Config);
        SessionManager node2Sessions = SessionManager.create(vertx, node2Config);

        Set<String> deliveredIds = ConcurrentHashMap.newKeySet();
        List<JsonObject> deliveredPayloads = new CopyOnWriteArrayList<>();

        var eb1 = vertx.eventBus().<JsonObject>consumer("mqtt.deliver.cmd-node-1", msg -> {
            deliveredPayloads.add(msg.body());
            deliveredIds.add(msg.body().getString("clientId") + ":" +
                    new String(msg.body().getBinary("payload"), StandardCharsets.UTF_8));
        });
        var eb2 = vertx.eventBus().<JsonObject>consumer("mqtt.deliver.cmd-node-2", msg -> {
            deliveredPayloads.add(msg.body());
            deliveredIds.add(msg.body().getString("clientId") + ":" +
                    new String(msg.body().getBinary("payload"), StandardCharsets.UTF_8));
        });

        KafkaCommandConsumer consumer1 = new KafkaCommandConsumer(vertx, node1Config, node1Sessions);
        KafkaCommandConsumer consumer2 = new KafkaCommandConsumer(vertx, node2Config, node2Sessions);

        Properties producerProps = new Properties();
        producerProps.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
        producerProps.put(ProducerConfig.ACKS_CONFIG, "all");
        producerProps.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        producerProps.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());

        try (KafkaProducer<String, String> producer = new KafkaProducer<>(producerProps);
             AdminClient admin = AdminClient.create(Map.of(
                     AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers()))) {

            // Phase 1: Single consumer in group receives initial batch across both partitions
            await(consumer1.start());
            sendCommand(producer, commandTopic, 0, "dev-a", "devices/dev-a/cmd", "phase1-p0");
            sendCommand(producer, commandTopic, 1, "dev-b", "devices/dev-b/cmd", "phase1-p1");

            waitUntil(() -> deliveredIds.contains("dev-a:phase1-p0") && deliveredIds.contains("dev-b:phase1-p1"),
                    20_000, "Consumer 1 must deliver initial commands from both partitions");

            // Phase 2: Second consumer joins the same group -> triggers real consumer group rebalance
            await(consumer2.start());
            // Give the consumer group a moment to complete rebalance, then publish phase-2 commands
            for (int i = 0; i < 6; i++) {
                sendCommand(producer, commandTopic, i % 2, "dev-r" + i, "devices/dev-r" + i + "/cmd", "rebalance-" + i);
            }

            waitUntil(() -> {
                for (int i = 0; i < 6; i++) {
                    if (!deliveredIds.contains("dev-r" + i + ":rebalance-" + i)) {
                        return false;
                    }
                }
                return true;
            }, 25_000, "Consumer group must deliver all commands across rebalance without loss");

            // Phase 3: Stop consumer 2 -> triggers rebalance back to consumer 1, verify continued delivery
            await(consumer2.stop());
            sendCommand(producer, commandTopic, 0, "dev-after", "devices/dev-after/cmd", "after-leave-0");
            sendCommand(producer, commandTopic, 1, "dev-after", "devices/dev-after/cmd", "after-leave-1");

            waitUntil(() -> deliveredIds.contains("dev-after:after-leave-0")
                            && deliveredIds.contains("dev-after:after-leave-1"),
                    25_000, "Surviving consumer 1 must deliver commands after consumer 2 leaves group");

            // Verify consumer group committed offsets advanced on Kafka broker
            waitUntil(() -> {
                try {
                    Map<TopicPartition, OffsetAndMetadata> offsets = admin
                            .listConsumerGroupOffsets(groupId)
                            .partitionsToOffsetAndMetadata()
                            .get(5, TimeUnit.SECONDS);
                    long totalCommitted = offsets.entrySet().stream()
                            .filter(e -> commandTopic.equals(e.getKey().topic()) && e.getValue() != null)
                            .mapToLong(e -> e.getValue().offset())
                            .sum();
                    return totalCommitted >= 10L;
                } catch (Exception e) {
                    return false;
                }
            }, 20_000, "Consumer group must commit offsets >= 10 to Kafka broker");

            assertTrue(consumer1.getCommandsDelivered() + consumer2.getCommandsDelivered() >= 10L);
            assertEquals(0L, consumer1.getCommandsFailed() + consumer2.getCommandsFailed());
            assertTrue(deliveredPayloads.size() >= 10);
        } finally {
            await(consumer1.stop());
            await(consumer2.stop());
            eb1.unregister();
            eb2.unregister();
        }
    }

    private static void sendCommand(KafkaProducer<String, String> producer,
            String topic, int partition, String clientId, String mqttTopic, String payload) throws Exception {
        JsonObject cmd = new JsonObject()
                .put("clientId", clientId)
                .put("topic", mqttTopic)
                .put("payload", Base64.getEncoder().encodeToString(payload.getBytes(StandardCharsets.UTF_8)))
                .put("qos", 1);
        producer.send(new ProducerRecord<>(topic, partition, clientId, cmd.encode()))
                .get(10, TimeUnit.SECONDS);
    }

    private static void waitUntil(java.util.function.BooleanSupplier condition, long timeoutMs, String failureMessage)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(200);
        }
        fail(failureMessage);
    }
}
