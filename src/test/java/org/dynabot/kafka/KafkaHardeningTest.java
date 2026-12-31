package org.dynabot.kafka;

import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import io.vertx.kafka.client.common.TopicPartition;
import io.vertx.kafka.client.consumer.KafkaConsumer;
import io.vertx.kafka.client.consumer.KafkaConsumerRecord;
import io.vertx.kafka.client.consumer.OffsetAndMetadata;
import io.vertx.kafka.client.producer.KafkaProducer;
import io.vertx.mqtt.MqttEndpoint;
import org.dynabot.acl.AclProvider;
import org.dynabot.acl.AclRule;
import org.dynabot.cluster.ClusterMessageRouter;
import org.dynabot.config.AppConfig;
import org.dynabot.metrics.MetricsVerticle;
import org.dynabot.mqtt.delivery.OutboundMessageDelivery;
import org.dynabot.session.ClientSession;
import org.dynabot.session.LocalSessionManager;
import org.dynabot.session.SessionManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(VertxExtension.class)
class KafkaHardeningTest {

    @Test
    void producerDefaultsEnforceAcksAllIdempotenceAndInFlightLimit() {
        AppConfig config = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("kafka", new JsonObject()
                                .put("enabled", true)
                                .put("bootstrap-servers", "localhost:9092")))));

        assertEquals("all", config.getKafkaProducerAcks());
        assertTrue(config.isKafkaProducerEnableIdempotence());
        assertEquals(5, config.getKafkaProducerMaxInFlightRequests());

        Map<String, String> producerConfig = KafkaPublisher.buildProducerConfig(config);
        assertEquals("all", producerConfig.get("acks"));
        assertEquals("true", producerConfig.get("enable.idempotence"));
        assertEquals("5", producerConfig.get("max.in.flight.requests.per.connection"));
    }

    @Test
    void publisherRejectsWithBackpressureMetricsWhenWriteQueueFull(Vertx vertx, VertxTestContext testContext)
            throws Throwable {
        AtomicBoolean writeQueueFull = new AtomicBoolean(true);
        AtomicBoolean sendCalled = new AtomicBoolean(false);

        @SuppressWarnings("unchecked")
        KafkaProducer<String, String> fakeProducer = (KafkaProducer<String, String>) Proxy.newProxyInstance(
                KafkaProducer.class.getClassLoader(),
                new Class<?>[] { KafkaProducer.class },
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "writeQueueFull":
                            return writeQueueFull.get();
                        case "send":
                            sendCalled.set(true);
                            return Future.succeededFuture(null);
                        case "flush":
                        case "close":
                            return Future.succeededFuture();
                        default:
                            return null;
                    }
                });

        AppConfig config = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("kafka", new JsonObject().put("enabled", true)))));

        long beforeGlobalMetric = MetricsVerticle.getKafkaBackpressureRejected();
        KafkaPublisher publisher = new KafkaPublisher(vertx, config, null, fakeProducer);

        publisher.publish("client-1", "sensors/temp", Buffer.buffer("42"))
                .onComplete(ar -> testContext.verify(() -> {
                    assertTrue(ar.failed(), "Publish must fail when writeQueueFull() is true");
                    assertTrue(ar.cause().getMessage().contains("backpressure"));
                    assertFalse(sendCalled.get(), "Producer send() must not be called when writeQueueFull() is true");
                    assertEquals(1L, publisher.getBackpressureRejectedCount());
                    assertEquals(beforeGlobalMetric + 1L, MetricsVerticle.getKafkaBackpressureRejected());
                    testContext.completeNow();
                }));

        assertTrue(testContext.awaitCompletion(5, TimeUnit.SECONDS));
    }

    @Test
    void commandConsumerDeliversCommandToOnlineClientViaEventBus(Vertx vertx, VertxTestContext testContext)
            throws Throwable {
        AppConfig config = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("cluster", new JsonObject().put("node-name", "node-1"))
                        .put("redis", new JsonObject().put("enabled", false))
                        .put("kafka", new JsonObject().put("enabled", true)))));

        SessionManager sessionManager = SessionManager.create(vertx, config);

        // Register listener simulating MqttBrokerVerticle's mqtt.deliver.<nodeId> consumer
        vertx.eventBus().<JsonObject>consumer("mqtt.deliver.node-1", msg -> testContext.verify(() -> {
            JsonObject body = msg.body();
            assertEquals("device-42", body.getString("clientId"));
            assertEquals("devices/device-42/cmd", body.getString("topic"));
            assertEquals("reboot", new String(body.getBinary("payload"), StandardCharsets.UTF_8));
            assertEquals(1, body.getInteger("qos"));
            testContext.completeNow();
        }));

        KafkaCommandConsumer consumer = new KafkaCommandConsumer(vertx, config, sessionManager, null);

        JsonObject command = new JsonObject()
                .put("clientId", "device-42")
                .put("topic", "devices/device-42/cmd")
                .put("payload", java.util.Base64.getEncoder().encodeToString("reboot".getBytes(StandardCharsets.UTF_8)))
                .put("qos", 1);

        @SuppressWarnings("unchecked")
        KafkaConsumerRecord<String, String> record = (KafkaConsumerRecord<String, String>) Proxy.newProxyInstance(
                KafkaConsumerRecord.class.getClassLoader(),
                new Class<?>[] { KafkaConsumerRecord.class },
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "topic":
                            return "dynamq.commands";
                        case "key":
                            return "device-42";
                        case "value":
                            return command.encode();
                        case "partition":
                            return 0;
                        case "offset":
                            return 1L;
                        default:
                            return null;
                    }
                });

        consumer.handleMessage(record);

        assertTrue(testContext.awaitCompletion(5, TimeUnit.SECONDS));
    }

    @Test
    void commandConsumerEnforcesOutboundBackpressureForLocalSession(Vertx vertx, VertxTestContext testContext)
            throws Throwable {
        MetricsVerticle.resetInMemoryMetrics();
        AppConfig config = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("acl", new JsonObject().put("enabled", false))
                        .put("cluster", new JsonObject().put("enabled", false).put("node-name", "node-1"))
                        .put("redis", new JsonObject().put("enabled", false))
                        .put("kafka", new JsonObject().put("enabled", true))
                        .put("mqtt", new JsonObject()
                                .put("max-inflight-messages", 1)
                                .put("max-queued-messages", 1)))));

        SessionManager sessionManager = SessionManager.create(vertx, config);
        java.util.List<String> published = new java.util.concurrent.CopyOnWriteArrayList<>();
        io.vertx.mqtt.MqttEndpoint endpoint = (io.vertx.mqtt.MqttEndpoint) Proxy.newProxyInstance(
                io.vertx.mqtt.MqttEndpoint.class.getClassLoader(),
                new Class<?>[] { io.vertx.mqtt.MqttEndpoint.class },
                (proxy, method, args) -> switch (method.getName()) {
                    case "clientIdentifier" -> "local-dev";
                    case "isConnected" -> true;
                    case "publish" -> {
                        published.add((String) args[0]);
                        yield Future.succeededFuture(1);
                    }
                    default -> null;
                });

        org.dynabot.session.ClientSession session = org.dynabot.session.ClientSession.builder()
                .clientId("local-dev")
                .cleanSession(true)
                .endpoint(endpoint)
                .context(vertx.getOrCreateContext())
                .build();
        session.ensureInitialized();
        sessionManager.updateSession(session);

        KafkaCommandConsumer consumer = new KafkaCommandConsumer(vertx, config, sessionManager, null);

        for (int i = 1; i <= 3; i++) {
            JsonObject cmd = new JsonObject()
                    .put("clientId", "local-dev")
                    .put("topic", "cmd/" + i)
                    .put("payload", java.util.Base64.getEncoder().encodeToString(("p" + i).getBytes(StandardCharsets.UTF_8)))
                    .put("qos", 1);
            @SuppressWarnings("unchecked")
            KafkaConsumerRecord<String, String> rec = (KafkaConsumerRecord<String, String>) Proxy.newProxyInstance(
                    KafkaConsumerRecord.class.getClassLoader(),
                    new Class<?>[] { KafkaConsumerRecord.class },
                    (proxy, method, args) -> switch (method.getName()) {
                        case "topic" -> "dynamq.commands";
                        case "key" -> "local-dev";
                        case "value" -> cmd.encode();
                        case "partition" -> 0;
                        case "offset" -> 1L;
                        default -> null;
                    });
            consumer.handleMessage(rec);
        }

        vertx.setTimer(150, id -> testContext.verify(() -> {
            assertEquals(1, published.size(), "Inflight cap=1 should allow only 1 immediate QoS 1 publish");
            assertEquals(1, session.getPendingQueue().size(), "Second QoS 1 message should be queued");
            assertEquals(1L, MetricsVerticle.getMessagesDropped(), "Third QoS 1 message should be dropped when queue full");
            testContext.completeNow();
        }));

        assertTrue(testContext.awaitCompletion(5, TimeUnit.SECONDS));
    }

    @Test
    void commandConsumerStartStopAndIdempotentCloseLifecycle(Vertx vertx, VertxTestContext testContext)
            throws Throwable {
        java.util.concurrent.atomic.AtomicInteger subscribeCalls = new java.util.concurrent.atomic.AtomicInteger(0);
        java.util.concurrent.atomic.AtomicInteger closeCalls = new java.util.concurrent.atomic.AtomicInteger(0);
        java.util.concurrent.atomic.AtomicReference<java.util.Set<String>> subscribedTopics =
                new java.util.concurrent.atomic.AtomicReference<>();

        @SuppressWarnings("unchecked")
        io.vertx.kafka.client.consumer.KafkaConsumer<String, String> fakeConsumer =
                (io.vertx.kafka.client.consumer.KafkaConsumer<String, String>) Proxy.newProxyInstance(
                        io.vertx.kafka.client.consumer.KafkaConsumer.class.getClassLoader(),
                        new Class<?>[] { io.vertx.kafka.client.consumer.KafkaConsumer.class },
                        (proxy, method, args) -> switch (method.getName()) {
                            case "handler", "exceptionHandler" -> proxy;
                            case "subscribe" -> {
                                subscribeCalls.incrementAndGet();
                                subscribedTopics.set((java.util.Set<String>) args[0]);
                                yield Future.succeededFuture();
                            }
                            case "close" -> {
                                closeCalls.incrementAndGet();
                                yield Future.succeededFuture();
                            }
                            default -> null;
                        });

        AppConfig config = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("redis", new JsonObject().put("enabled", false))
                        .put("kafka", new JsonObject()
                                .put("enabled", true)
                                .put("topic-prefix", "iot.")))));
        SessionManager sessionManager = SessionManager.create(vertx, config);

        KafkaCommandConsumer consumer = new KafkaCommandConsumer(vertx, config, sessionManager, fakeConsumer);
        assertFalse(consumer.isRunning());

        consumer.start()
                .compose(v -> {
                    testContext.verify(() -> {
                        assertTrue(consumer.isRunning());
                        assertEquals(1, subscribeCalls.get());
                        assertTrue(subscribedTopics.get().contains("dynamq.commands"));
                        assertTrue(subscribedTopics.get().contains("iot.commands"));
                    });
                    // Calling start() a second time is a no-op
                    return consumer.start();
                })
                .compose(v -> {
                    testContext.verify(() -> assertEquals(1, subscribeCalls.get()));
                    return consumer.stop();
                })
                .compose(v -> {
                    testContext.verify(() -> {
                        assertFalse(consumer.isRunning());
                        assertEquals(1, closeCalls.get());
                    });
                    // Calling stop() a second time is idempotent
                    return consumer.stop();
                })
                .onComplete(testContext.succeeding(v -> testContext.verify(() -> {
                    assertEquals(1, closeCalls.get(), "close() must only be called once");
                    testContext.completeNow();
                })));

        assertTrue(testContext.awaitCompletion(5, TimeUnit.SECONDS));
    }

    @Test
    void commandConsumerTracksFailedCommandsOnInvalidPayload(Vertx vertx) {
        MetricsVerticle.resetInMemoryMetrics();
        AppConfig config = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("redis", new JsonObject().put("enabled", false))
                        .put("kafka", new JsonObject().put("enabled", true)))));
        SessionManager sessionManager = SessionManager.create(vertx, config);
        KafkaCommandConsumer consumer = new KafkaCommandConsumer(vertx, config, sessionManager, null);

        @SuppressWarnings("unchecked")
        KafkaConsumerRecord<String, String> badRecord = (KafkaConsumerRecord<String, String>) Proxy.newProxyInstance(
                KafkaConsumerRecord.class.getClassLoader(),
                new Class<?>[] { KafkaConsumerRecord.class },
                (proxy, method, args) -> switch (method.getName()) {
                    case "topic" -> "dynamq.commands";
                    case "value" -> "not-json";
                    case "partition" -> 0;
                    case "offset" -> 1L;
                    default -> null;
                });

        consumer.handleMessage(badRecord);
        assertEquals(1L, consumer.getCommandsReceived());
        assertEquals(1L, consumer.getCommandsFailed());
        assertEquals(1L, MetricsVerticle.getKafkaCommandsReceived());
        assertEquals(1L, MetricsVerticle.getKafkaCommandsFailed());
    }

    @Test
    void appConfigDefaultsKafkaConsumerAutoCommitToFalseAndAllowsOverride() {
        AppConfig defaultConfig = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("kafka", new JsonObject().put("enabled", true)))));
        assertFalse(defaultConfig.isKafkaConsumerEnableAutoCommit(),
                "kafkaConsumerEnableAutoCommit must default to false");

        AppConfig overrideConfig = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("kafka", new JsonObject()
                                .put("enabled", true)
                                .put("consumer", new JsonObject().put("enable-auto-commit", true))))));
        assertTrue(overrideConfig.isKafkaConsumerEnableAutoCommit(),
                "Explicit enable-auto-commit=true override must be respected");
    }

    @Test
    void commandConsumerEnforcesAclSubscribePermissionOnLocalDelivery(Vertx vertx, VertxTestContext testContext)
            throws Throwable {
        MetricsVerticle.resetInMemoryMetrics();
        AppConfig config = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("acl", new JsonObject().put("enabled", true))
                        .put("cluster", new JsonObject().put("enabled", false).put("node-name", "node-1"))
                        .put("redis", new JsonObject().put("enabled", false))
                        .put("kafka", new JsonObject().put("enabled", true)))));

        SessionManager sessionManager = SessionManager.create(vertx, config);
        List<String> publishedTopics = new CopyOnWriteArrayList<>();
        ClientSession session = createConnectedSession(vertx, "acl-device", "user-1", publishedTopics);
        sessionManager.updateSession(session);

        List<String> checkedActions = new CopyOnWriteArrayList<>();
        List<String> checkedTopics = new CopyOnWriteArrayList<>();
        AclProvider aclProvider = new StubAclProvider((clientId, username, action, topic) -> {
            checkedActions.add(action);
            checkedTopics.add(topic);
            return Future.succeededFuture("devices/acl-device/allowed".equals(topic));
        });

        List<Map<TopicPartition, OffsetAndMetadata>> commits = new CopyOnWriteArrayList<>();
        KafkaConsumer<String, String> fakeConsumer = createRecordingConsumer(commits, new AtomicInteger(), new AtomicInteger());

        KafkaCommandConsumer consumer = new KafkaCommandConsumer(
                vertx, config, sessionManager, null, aclProvider,
                new OutboundMessageDelivery(sessionManager, config), fakeConsumer);

        // Allowed topic -> delivered & committed
        consumer.handleMessage(createCommandRecord(0, 10L, new JsonObject()
                .put("clientId", "acl-device")
                .put("topic", "devices/acl-device/allowed")
                .put("payload", "plain-text-ok")
                .put("qos", 1)));

        // Denied topic -> blocked, failed metrics incremented, still committed (terminal)
        consumer.handleMessage(createCommandRecord(0, 11L, new JsonObject()
                .put("clientId", "acl-device")
                .put("topic", "devices/acl-device/denied")
                .put("payload", "secret")
                .put("qos", 1)));

        vertx.setTimer(150, id -> testContext.verify(() -> {
            assertEquals(List.of(AclProvider.ACTION_SUBSCRIBE, AclProvider.ACTION_SUBSCRIBE), checkedActions);
            assertEquals(List.of("devices/acl-device/allowed", "devices/acl-device/denied"), checkedTopics);
            assertEquals(List.of("devices/acl-device/allowed"), publishedTopics,
                    "Only ACL-allowed topic must be delivered");
            assertEquals(1L, consumer.getCommandsDelivered());
            assertEquals(1L, consumer.getCommandsFailed());
            assertEquals(1L, MetricsVerticle.getKafkaCommandsFailed());
            assertFalse(commits.isEmpty(), "Terminal ACL allow/deny outcomes must commit offsets");
            Map<TopicPartition, OffsetAndMetadata> lastCommit = commits.get(commits.size() - 1);
            assertEquals(12L, lastCommit.get(new TopicPartition("dynamq.commands", 0)).getOffset());
            testContext.completeNow();
        }));

        assertTrue(testContext.awaitCompletion(5, TimeUnit.SECONDS));
    }

    @Test
    void commandConsumerFailsClosedWhenAclEnabledAndProviderNullOrFailing(Vertx vertx, VertxTestContext testContext)
            throws Throwable {
        MetricsVerticle.resetInMemoryMetrics();
        AppConfig config = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("acl", new JsonObject().put("enabled", true))
                        .put("cluster", new JsonObject().put("enabled", false).put("node-name", "node-1"))
                        .put("redis", new JsonObject().put("enabled", false))
                        .put("kafka", new JsonObject().put("enabled", true)))));

        SessionManager sessionManager = SessionManager.create(vertx, config);
        List<String> publishedTopics = new CopyOnWriteArrayList<>();
        ClientSession session = createConnectedSession(vertx, "fail-closed-dev", "user-2", publishedTopics);
        sessionManager.updateSession(session);

        // Case 1: null AclProvider with acl.enabled=true -> fail closed, terminal commit
        List<Map<TopicPartition, OffsetAndMetadata>> nullAclCommits = new CopyOnWriteArrayList<>();
        KafkaConsumer<String, String> nullAclKafka = createRecordingConsumer(nullAclCommits, new AtomicInteger(), new AtomicInteger());
        KafkaCommandConsumer nullAclConsumer = new KafkaCommandConsumer(
                vertx, config, sessionManager, null, null,
                new OutboundMessageDelivery(sessionManager, config), nullAclKafka);

        nullAclConsumer.handleMessage(createCommandRecord(0, 5L, new JsonObject()
                .put("clientId", "fail-closed-dev")
                .put("topic", "devices/fail-closed-dev/cmd")
                .put("payload", "ping")
                .put("qos", 1)));

        // Case 2: failing AclProvider -> fail closed, transient (NO commit)
        List<Map<TopicPartition, OffsetAndMetadata>> failingAclCommits = new CopyOnWriteArrayList<>();
        KafkaConsumer<String, String> failingAclKafka = createRecordingConsumer(failingAclCommits, new AtomicInteger(), new AtomicInteger());
        AclProvider failingAcl = new StubAclProvider((c, u, a, t) -> Future.failedFuture("Redis ACL timeout"));
        KafkaCommandConsumer failingAclConsumer = new KafkaCommandConsumer(
                vertx, config, sessionManager, null, failingAcl,
                new OutboundMessageDelivery(sessionManager, config), failingAclKafka);

        failingAclConsumer.handleMessage(createCommandRecord(0, 6L, new JsonObject()
                .put("clientId", "fail-closed-dev")
                .put("topic", "devices/fail-closed-dev/cmd")
                .put("payload", "ping")
                .put("qos", 1)));

        vertx.setTimer(150, id -> testContext.verify(() -> {
            assertTrue(publishedTopics.isEmpty(), "No messages may be delivered when ACL fails closed");
            assertEquals(1L, nullAclConsumer.getCommandsFailed());
            assertEquals(1L, failingAclConsumer.getCommandsFailed());
            assertEquals(2L, MetricsVerticle.getKafkaCommandsFailed());
            assertEquals(1, nullAclCommits.size(), "Deterministic null-provider denial should commit offset");
            assertTrue(failingAclCommits.isEmpty(), "Transient ACL provider failure must NOT commit offset");
            testContext.completeNow();
        }));

        assertTrue(testContext.awaitCompletion(5, TimeUnit.SECONDS));
    }

    @Test
    void commandConsumerRejectsInvalidTopicsOversizedPayloadsAndInvalidQosWithoutCallingDeliver(Vertx vertx) {
        MetricsVerticle.resetInMemoryMetrics();
        AppConfig config = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("acl", new JsonObject().put("enabled", false))
                        .put("cluster", new JsonObject().put("enabled", false).put("node-name", "node-1"))
                        .put("redis", new JsonObject().put("enabled", false))
                        .put("mqtt", new JsonObject().put("max-message-size", 8))
                        .put("kafka", new JsonObject().put("enabled", true)))));

        SessionManager sessionManager = SessionManager.create(vertx, config);
        List<String> publishedTopics = new CopyOnWriteArrayList<>();
        ClientSession session = createConnectedSession(vertx, "val-dev", "user-v", publishedTopics);
        sessionManager.updateSession(session);

        AtomicInteger deliverCalls = new AtomicInteger(0);
        OutboundMessageDelivery spyDelivery = new OutboundMessageDelivery(sessionManager, config) {
            @Override
            public boolean deliver(ClientSession s, String topic, Buffer payload, int qos, boolean retain,
                    Runnable onAccepted) {
                deliverCalls.incrementAndGet();
                return super.deliver(s, topic, payload, qos, retain, onAccepted);
            }
        };

        List<Map<TopicPartition, OffsetAndMetadata>> commits = new CopyOnWriteArrayList<>();
        KafkaConsumer<String, String> fakeConsumer = createRecordingConsumer(commits, new AtomicInteger(), new AtomicInteger());
        KafkaCommandConsumer consumer = new KafkaCommandConsumer(
                vertx, config, sessionManager, null, null, spyDelivery, fakeConsumer);

        long offset = 0L;
        // Invalid topics: '+', '#', '\u0000', empty
        consumer.handleMessage(createCommandRecord(0, offset++, new JsonObject()
                .put("clientId", "val-dev").put("topic", "devices/+/cmd").put("payload", "ok").put("qos", 1)));
        consumer.handleMessage(createCommandRecord(0, offset++, new JsonObject()
                .put("clientId", "val-dev").put("topic", "devices/#").put("payload", "ok").put("qos", 1)));
        consumer.handleMessage(createCommandRecord(0, offset++, new JsonObject()
                .put("clientId", "val-dev").put("topic", "devices/\u0000/cmd").put("payload", "ok").put("qos", 1)));
        consumer.handleMessage(createCommandRecord(0, offset++, new JsonObject()
                .put("clientId", "val-dev").put("topic", "").put("payload", "ok").put("qos", 1)));

        // Oversized payload (> 8 bytes decoded)
        String bigBase64 = java.util.Base64.getEncoder().encodeToString("123456789".getBytes(StandardCharsets.UTF_8));
        consumer.handleMessage(createCommandRecord(0, offset++, new JsonObject()
                .put("clientId", "val-dev").put("topic", "devices/val-dev/cmd").put("payload", bigBase64).put("qos", 1)));

        // Invalid QoS: null, -1, 3, string
        consumer.handleMessage(createCommandRecord(0, offset++, new JsonObject()
                .put("clientId", "val-dev").put("topic", "devices/val-dev/cmd").put("payload", "ok").putNull("qos")));
        consumer.handleMessage(createCommandRecord(0, offset++, new JsonObject()
                .put("clientId", "val-dev").put("topic", "devices/val-dev/cmd").put("payload", "ok").put("qos", -1)));
        consumer.handleMessage(createCommandRecord(0, offset++, new JsonObject()
                .put("clientId", "val-dev").put("topic", "devices/val-dev/cmd").put("payload", "ok").put("qos", 3)));
        consumer.handleMessage(createCommandRecord(0, offset++, new JsonObject()
                .put("clientId", "val-dev").put("topic", "devices/val-dev/cmd").put("payload", "ok").put("qos", "1")));

        assertEquals(0, deliverCalls.get(), "OutboundMessageDelivery.deliver must not be called for invalid commands");
        assertEquals(offset, consumer.getCommandsFailed());
        assertEquals(offset, MetricsVerticle.getKafkaCommandsFailed());
        assertEquals((int) offset, commits.size(), "Each terminal validation failure must commit its offset");
        assertEquals(offset, commits.get(commits.size() - 1).get(new TopicPartition("dynamq.commands", 0)).getOffset());
    }

    @Test
    void outboundMessageDeliveryRejectsInvalidQosBeforeMutatingStateOrPersistingToRedis(Vertx vertx) {
        AppConfig config = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("redis", new JsonObject().put("enabled", false)))));

        AtomicInteger savePendingCalls = new AtomicInteger(0);
        AtomicInteger saveQueuedCalls = new AtomicInteger(0);
        SessionManager spySessionManager = new LocalSessionManager() {
            @Override
            public Future<Void> savePendingMessage(String clientId, ClientSession.PendingMessage message) {
                savePendingCalls.incrementAndGet();
                return Future.succeededFuture();
            }

            @Override
            public Future<Void> saveQueuedMessages(String clientId, Collection<ClientSession.QueuedMessage> messages) {
                saveQueuedCalls.incrementAndGet();
                return Future.succeededFuture();
            }
        };

        List<String> published = new CopyOnWriteArrayList<>();
        ClientSession persistentSession = ClientSession.builder()
                .clientId("qos-guard-dev")
                .cleanSession(false)
                .endpoint(createMockEndpoint("qos-guard-dev", published))
                .context(vertx.getOrCreateContext())
                .build();
        persistentSession.ensureInitialized();

        OutboundMessageDelivery delivery = new OutboundMessageDelivery(spySessionManager, config);
        AtomicInteger acceptedCalls = new AtomicInteger(0);

        assertFalse(delivery.deliver(persistentSession, "cmd/bad-high", Buffer.buffer("x"), 3, false,
                acceptedCalls::incrementAndGet));
        assertFalse(delivery.deliver(persistentSession, "cmd/bad-low", Buffer.buffer("x"), -1, false,
                acceptedCalls::incrementAndGet));

        assertEquals(0, acceptedCalls.get(), "onAccepted must not run for invalid QoS");
        assertTrue(published.isEmpty(), "Endpoint publish must not be called for invalid QoS");
        assertTrue(persistentSession.getPendingQoS1().isEmpty(), "pendingQoS1 must remain empty");
        assertTrue(persistentSession.getPendingQoS2().isEmpty(), "pendingQoS2 must remain empty");
        assertTrue(persistentSession.getPendingQueue().isEmpty(), "pendingQueue must remain empty");
        assertEquals(0, savePendingCalls.get(), "Redis pending persistence must not be invoked for invalid QoS");
        assertEquals(0, saveQueuedCalls.get(), "Redis queue persistence must not be invoked for invalid QoS");
    }

    @Test
    void commandConsumerPreservesContiguousPartitionCommitOrderingAndSkipsTransientFailures(
            Vertx vertx, VertxTestContext testContext) throws Throwable {
        MetricsVerticle.resetInMemoryMetrics();
        AppConfig config = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("acl", new JsonObject().put("enabled", false))
                        .put("cluster", new JsonObject().put("enabled", false).put("node-name", "node-1"))
                        .put("redis", new JsonObject().put("enabled", false))
                        .put("kafka", new JsonObject().put("enabled", true)))));

        Promise<Optional<ClientSession>> slowLookup = Promise.promise();
        Promise<Optional<ClientSession>> failingLookup = Promise.promise();
        SessionManager customSessionManager = new LocalSessionManager() {
            @Override
            public Future<Optional<ClientSession>> getSession(String clientId) {
                if ("slow-client".equals(clientId)) {
                    return slowLookup.future();
                }
                if ("transient-fail-client".equals(clientId)) {
                    return failingLookup.future();
                }
                return super.getSession(clientId);
            }
        };

        List<String> published = new CopyOnWriteArrayList<>();
        ClientSession fastSession = createConnectedSession(vertx, "fast-client", "u1", published);
        ClientSession slowSession = createConnectedSession(vertx, "slow-client", "u2", published);
        customSessionManager.updateSession(fastSession);

        List<Map<TopicPartition, OffsetAndMetadata>> commits = new CopyOnWriteArrayList<>();
        AtomicInteger pauseCalls = new AtomicInteger(0);
        AtomicInteger resumeCalls = new AtomicInteger(0);
        KafkaConsumer<String, String> fakeConsumer = createRecordingConsumer(commits, pauseCalls, resumeCalls);

        // maxInFlightRecords = 2 to verify pause/resume backpressure as well
        KafkaCommandConsumer consumer = new KafkaCommandConsumer(
                vertx, config, customSessionManager, null, null,
                new OutboundMessageDelivery(customSessionManager, config), fakeConsumer, 2);

        // Partition 0: offset 0 is slow, offset 1 completes immediately -> must NOT commit offset 2 yet
        consumer.handleMessage(createCommandRecord(0, 0L, new JsonObject()
                .put("clientId", "slow-client").put("topic", "t/0").put("payload", "a").put("qos", 1)));
        consumer.handleMessage(createCommandRecord(0, 1L, new JsonObject()
                .put("clientId", "fast-client").put("topic", "t/1").put("payload", "b").put("qos", 1)));

        // Partition 1: offset 0 fails transiently, offset 1 succeeds -> must NOT commit partition 1
        consumer.handleMessage(createCommandRecord(1, 0L, new JsonObject()
                .put("clientId", "transient-fail-client").put("topic", "t/fail").put("payload", "c").put("qos", 1)));
        consumer.handleMessage(createCommandRecord(1, 1L, new JsonObject()
                .put("clientId", "fast-client").put("topic", "t/ok").put("payload", "d").put("qos", 1)));

        vertx.setTimer(100, id -> {
            testContext.verify(() -> {
                assertTrue(pauseCalls.get() >= 1, "Consumer must pause when in-flight limit is reached");
                assertTrue(commits.isEmpty(),
                        "Offset 1 on partition 0 must not commit while offset 0 is still in-flight");
            });

            // Now fail partition 1 offset 0 transiently and complete partition 0 offset 0
            failingLookup.fail("Redis temporarily unavailable");
            slowLookup.complete(Optional.of(slowSession));

            vertx.setTimer(150, id2 -> testContext.verify(() -> {
                assertTrue(resumeCalls.get() >= 1, "Consumer must resume once in-flight count drains");
                TopicPartition p0 = new TopicPartition("dynamq.commands", 0);
                TopicPartition p1 = new TopicPartition("dynamq.commands", 1);

                boolean p0CommittedTo2 = commits.stream()
                        .anyMatch(m -> m.containsKey(p0) && m.get(p0).getOffset() == 2L);
                boolean p1Committed = commits.stream().anyMatch(m -> m.containsKey(p1));

                assertTrue(p0CommittedTo2, "Partition 0 must advance contiguous commit to offset 2");
                assertFalse(p1Committed, "Partition 1 must not commit after transient failure on offset 0");
                testContext.completeNow();
            }));
        });

        assertTrue(testContext.awaitCompletion(5, TimeUnit.SECONDS));
    }

    @Test
    void commandConsumerSkipsCommitOnTransientClusterRouterFailureAndWhenAutoCommitEnabled(
            Vertx vertx, VertxTestContext testContext) throws Throwable {
        MetricsVerticle.resetInMemoryMetrics();
        AppConfig manualCommitConfig = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("acl", new JsonObject().put("enabled", false))
                        .put("cluster", new JsonObject().put("enabled", false).put("node-name", "node-1"))
                        .put("redis", new JsonObject().put("enabled", false))
                        .put("kafka", new JsonObject().put("enabled", true)))));

        SessionManager remoteNodeSessionManager = new LocalSessionManager() {
            @Override
            public Future<Optional<String>> getClientNode(String clientId) {
                return Future.succeededFuture(Optional.of("node-2"));
            }
        };

        ClusterMessageRouter failingRouter = new ClusterMessageRouter(vertx, remoteNodeSessionManager, manualCommitConfig) {
            @Override
            public Future<Void> routeToClient(String clientId, String topic, byte[] payload, int qos, boolean retain) {
                return Future.failedFuture("Cross-node Redis publish failed");
            }
        };

        List<Map<TopicPartition, OffsetAndMetadata>> commits = new CopyOnWriteArrayList<>();
        KafkaConsumer<String, String> fakeConsumer = createRecordingConsumer(commits, new AtomicInteger(), new AtomicInteger());
        KafkaCommandConsumer manualConsumer = new KafkaCommandConsumer(
                vertx, manualCommitConfig, remoteNodeSessionManager, failingRouter, null,
                new OutboundMessageDelivery(remoteNodeSessionManager, manualCommitConfig), fakeConsumer);

        manualConsumer.handleMessage(createCommandRecord(0, 7L, new JsonObject()
                .put("clientId", "remote-dev").put("topic", "devices/remote/cmd").put("payload", "go").put("qos", 1)));

        // Also verify auto-commit=true never invokes manual consumer.commit()
        AppConfig autoCommitConfig = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("acl", new JsonObject().put("enabled", false))
                        .put("cluster", new JsonObject().put("enabled", false).put("node-name", "node-1"))
                        .put("redis", new JsonObject().put("enabled", false))
                        .put("kafka", new JsonObject()
                                .put("enabled", true)
                                .put("consumer", new JsonObject().put("enable-auto-commit", true))))));
        List<Map<TopicPartition, OffsetAndMetadata>> autoCommits = new CopyOnWriteArrayList<>();
        KafkaConsumer<String, String> autoFakeConsumer = createRecordingConsumer(autoCommits, new AtomicInteger(), new AtomicInteger());
        KafkaCommandConsumer autoConsumer = new KafkaCommandConsumer(
                vertx, autoCommitConfig, SessionManager.create(vertx, autoCommitConfig), null, null,
                new OutboundMessageDelivery(SessionManager.create(vertx, autoCommitConfig), autoCommitConfig),
                autoFakeConsumer);
        autoConsumer.handleMessage(createCommandRecord(0, 8L, new JsonObject()
                .put("clientId", "any-dev").put("topic", "devices/any/cmd").put("payload", "go").put("qos", 1)));

        vertx.setTimer(150, id -> testContext.verify(() -> {
            assertTrue(commits.isEmpty(), "Transient cluster routing failure must not commit offset");
            assertEquals(1L, manualConsumer.getCommandsFailed());
            assertTrue(autoCommits.isEmpty(), "Manual commit must not run when enable-auto-commit=true");
            failingRouter.stop();
            testContext.completeNow();
        }));

        assertTrue(testContext.awaitCompletion(5, TimeUnit.SECONDS));
    }

    private static ClientSession createConnectedSession(Vertx vertx, String clientId, String username,
            List<String> publishedTopics) {
        ClientSession session = ClientSession.builder()
                .clientId(clientId)
                .username(username)
                .cleanSession(true)
                .endpoint(createMockEndpoint(clientId, publishedTopics))
                .context(vertx.getOrCreateContext())
                .build();
        session.ensureInitialized();
        return session;
    }

    private static MqttEndpoint createMockEndpoint(String clientId, List<String> publishedTopics) {
        return (MqttEndpoint) Proxy.newProxyInstance(
                MqttEndpoint.class.getClassLoader(),
                new Class<?>[] { MqttEndpoint.class },
                (proxy, method, args) -> switch (method.getName()) {
                    case "clientIdentifier" -> clientId;
                    case "isConnected" -> true;
                    case "publish" -> {
                        publishedTopics.add((String) args[0]);
                        yield Future.succeededFuture(1);
                    }
                    default -> null;
                });
    }

    @SuppressWarnings("unchecked")
    private static KafkaConsumerRecord<String, String> createCommandRecord(int partition, long offset, JsonObject cmd) {
        return (KafkaConsumerRecord<String, String>) Proxy.newProxyInstance(
                KafkaConsumerRecord.class.getClassLoader(),
                new Class<?>[] { KafkaConsumerRecord.class },
                (proxy, method, args) -> switch (method.getName()) {
                    case "topic" -> "dynamq.commands";
                    case "key" -> cmd.getString("clientId");
                    case "value" -> cmd.encode();
                    case "partition" -> partition;
                    case "offset" -> offset;
                    default -> null;
                });
    }

    @SuppressWarnings("unchecked")
    private static KafkaConsumer<String, String> createRecordingConsumer(
            List<Map<TopicPartition, OffsetAndMetadata>> commits,
            AtomicInteger pauseCalls,
            AtomicInteger resumeCalls) {
        return (KafkaConsumer<String, String>) Proxy.newProxyInstance(
                KafkaConsumer.class.getClassLoader(),
                new Class<?>[] { KafkaConsumer.class },
                (proxy, method, args) -> switch (method.getName()) {
                    case "handler", "exceptionHandler" -> proxy;
                    case "pause" -> {
                        pauseCalls.incrementAndGet();
                        yield proxy;
                    }
                    case "resume" -> {
                        resumeCalls.incrementAndGet();
                        yield proxy;
                    }
                    case "commit" -> {
                        if (args != null && args.length == 1 && args[0] instanceof Map<?, ?> map) {
                            Map<TopicPartition, OffsetAndMetadata> typed = (Map<TopicPartition, OffsetAndMetadata>) map;
                            commits.add(Map.copyOf(typed));
                            yield Future.succeededFuture(typed);
                        }
                        yield Future.succeededFuture();
                    }
                    case "subscribe", "close" -> Future.succeededFuture();
                    default -> null;
                });
    }

    @FunctionalInterface
    private interface AclCheckFn {
        Future<Boolean> check(String clientId, String username, String action, String topic);
    }

    private static final class StubAclProvider implements AclProvider {
        private final AclCheckFn checkFn;

        private StubAclProvider(AclCheckFn checkFn) {
            this.checkFn = checkFn;
        }

        @Override
        public Future<Boolean> checkPermission(String clientId, String username, String action, String topic) {
            return checkFn.check(clientId, username, action, topic);
        }

        @Override
        public Future<Void> reload() {
            return Future.succeededFuture();
        }

        @Override
        public Future<Void> addRule(AclRule rule) {
            return Future.succeededFuture();
        }

        @Override
        public Future<Void> removeRule(String ruleId) {
            return Future.succeededFuture();
        }
    }
}
