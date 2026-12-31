package org.dynabot.mqtt.handler;

import io.netty.handler.codec.mqtt.MqttQoS;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import io.vertx.mqtt.messages.MqttPublishMessage;
import org.dynabot.TestConfigs;
import org.dynabot.acl.AclProvider;
import org.dynabot.acl.NoOpAclProvider;
import org.dynabot.auth.NoOpAuthProvider;
import org.dynabot.cluster.ClusterMessageRouter;
import org.dynabot.config.AppConfig;
import org.dynabot.kafka.KafkaPublisher;
import org.dynabot.mqtt.TestMqttEndpoint;
import org.dynabot.mqtt.delivery.OutboundMessageDelivery;
import org.dynabot.retain.LocalRetainMessageStore;
import org.dynabot.retain.RetainMessageStore;
import org.dynabot.retain.RetainedMessage;
import org.dynabot.retain.RetainedMessagePage;
import org.dynabot.session.ClientSession;
import org.dynabot.session.LocalOfflineMessageStore;
import org.dynabot.session.LocalSessionManager;
import org.dynabot.session.OfflineMessage;
import org.dynabot.session.OfflineMessageStore;
import org.dynabot.session.SessionManager;
import org.dynabot.subscription.SubscriptionManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(VertxExtension.class)
class PublishAckAndOfflineRetainTest {

    private AppConfig testConfig() {
        return new AppConfig(TestConfigs.withTestSecurity(new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("cluster", new JsonObject().put("enabled", false).put("node-name", "node-test"))
                        .put("redis", new JsonObject().put("enabled", false))
                        .put("kafka", new JsonObject().put("enabled", false))
                        .put("mqtt", new JsonObject().put("offline-queue-max-size", 100)))));
    }

    @Test
    void qos1AndQos2AckDeferredUntilPipelineCompletes(Vertx vertx, VertxTestContext ctx) {
        AppConfig config = testConfig();
        LocalSessionManager sessionManager = new LocalSessionManager();
        SubscriptionManager subscriptionManager = SubscriptionManager.create(vertx);
        OutboundMessageDelivery delivery = new OutboundMessageDelivery(sessionManager, config);

        Promise<Void> retainPromise1 = Promise.promise();
        Promise<Void> retainPromise2 = Promise.promise();
        AtomicInteger retainCalls = new AtomicInteger(0);

        RetainMessageStore delayedRetainStore = new LocalRetainMessageStore() {
            @Override
            public Future<Void> store(String topic, Buffer payload, int qos) {
                return retainCalls.incrementAndGet() == 1 ? retainPromise1.future() : retainPromise2.future();
            }
        };

        PublishHandler handler = new PublishHandler(
                sessionManager, subscriptionManager, delayedRetainStore, null,
                new NoOpAclProvider(), delivery, null, null);

        TestMqttEndpoint pubEndpoint = new TestMqttEndpoint("pub-defer", false);
        ClientSession pubSession = sessionManager.createSession("pub-defer", false).result();
        pubSession.setEndpoint(pubEndpoint.endpoint());

        MqttPublishMessage qos1Msg = TestMqttEndpoint.createPublishMessage(
                "telemetry/temp", "21.0", MqttQoS.AT_LEAST_ONCE, false, true, 11);
        MqttPublishMessage qos2Msg = TestMqttEndpoint.createPublishMessage(
                "telemetry/temp", "22.0", MqttQoS.EXACTLY_ONCE, false, true, 12);

        Future<Void> qos1Future = handler.handle(pubEndpoint.endpoint(), pubSession, qos1Msg);

        ctx.verify(() -> {
            assertFalse(qos1Future.isComplete(), "QoS 1 future must not complete while retain store is pending");
            assertTrue(pubEndpoint.sentPubacks.isEmpty(), "PUBACK must not be sent before pipeline completes");
        });

        retainPromise1.complete();

        qos1Future.compose(v -> {
            ctx.verify(() -> assertEquals(List.of(11), pubEndpoint.sentPubacks,
                    "PUBACK must be sent once pipeline completes"));

            Future<Void> qos2Future = handler.handle(pubEndpoint.endpoint(), pubSession, qos2Msg);
            ctx.verify(() -> {
                assertFalse(qos2Future.isComplete(), "QoS 2 future must not complete while retain store is pending");
                assertTrue(pubEndpoint.sentPubrecs.isEmpty(), "PUBREC must not be sent before pipeline completes");
            });

            retainPromise2.complete();
            return qos2Future;
        }).onComplete(ctx.succeeding(v -> ctx.verify(() -> {
            assertEquals(List.of(12), pubEndpoint.sentPubrecs,
                    "PUBREC must be sent once pipeline completes");
            ctx.completeNow();
        })));
    }

    @Test
    void failingRetainStoreWithholdsPubAckAndPubRec(Vertx vertx, VertxTestContext ctx) {
        AppConfig config = testConfig();
        LocalSessionManager sessionManager = new LocalSessionManager();
        SubscriptionManager subscriptionManager = SubscriptionManager.create(vertx);
        OutboundMessageDelivery delivery = new OutboundMessageDelivery(sessionManager, config);

        RetainMessageStore failingRetain = new RetainMessageStore() {
            @Override
            public Future<Void> store(String topic, Buffer payload, int qos) {
                return Future.failedFuture("retain store unavailable");
            }

            @Override
            public Future<Optional<RetainedMessage>> get(String topic) {
                return Future.succeededFuture(Optional.empty());
            }

            @Override
            public Future<Void> remove(String topic) {
                return Future.failedFuture("retain store unavailable");
            }

            @Override
            public Future<List<RetainedMessage>> getMatching(String topicFilter) {
                return Future.succeededFuture(Collections.emptyList());
            }

            @Override
            public Future<RetainedMessagePage> list(String prefix, String cursor, int limit) {
                return Future.succeededFuture(new RetainedMessagePage(Collections.emptyList(), "0", false));
            }
        };

        PublishHandler handler = new PublishHandler(
                sessionManager, subscriptionManager, failingRetain, null,
                new NoOpAclProvider(), delivery, null, null);

        TestMqttEndpoint ep = new TestMqttEndpoint("pub-retain-fail", false);
        ClientSession session = sessionManager.createSession("pub-retain-fail", false).result();
        session.setEndpoint(ep.endpoint());

        MqttPublishMessage qos1 = TestMqttEndpoint.createPublishMessage(
                "sensors/a", "1", MqttQoS.AT_LEAST_ONCE, false, true, 101);
        MqttPublishMessage qos2 = TestMqttEndpoint.createPublishMessage(
                "sensors/b", "2", MqttQoS.EXACTLY_ONCE, false, true, 102);

        handler.handle(ep.endpoint(), session, qos1)
                .recover(err -> {
                    ctx.verify(() -> assertTrue(ep.sentPubacks.isEmpty(), "PUBACK must be withheld on retain failure"));
                    return handler.handle(ep.endpoint(), session, qos2);
                })
                .onComplete(ctx.failing(err -> ctx.verify(() -> {
                    assertTrue(ep.sentPubrecs.isEmpty(), "PUBREC must be withheld on retain failure");
                    assertFalse(session.getInboundQoS2().contains(102),
                            "inboundQoS2 entry must be rolled back on publishInternal failure");
                    ctx.completeNow();
                })));
    }

    @Test
    void failingOfflineStoreWithholdsPubAckAndPubRec(Vertx vertx, VertxTestContext ctx) {
        AppConfig config = testConfig();
        LocalSessionManager sessionManager = new LocalSessionManager();
        SubscriptionManager subscriptionManager = SubscriptionManager.create(vertx);
        OutboundMessageDelivery delivery = new OutboundMessageDelivery(sessionManager, config);

        // Create a disconnected persistent subscriber so offline enqueue is triggered
        ClientSession offlineSub = sessionManager.createSession("offline-sub", false).result();
        offlineSub.setEndpoint(null);
        offlineSub.addSubscription("orders/#", 2);
        subscriptionManager.addSubscription("offline-sub", "orders/#", 2);
        subscriptionManager.removeLocalSubscriptions("offline-sub");

        OfflineMessageStore failingOfflineStore = new OfflineMessageStore() {
            @Override
            public Future<Void> enqueue(String clientId, OfflineMessage message) {
                return Future.failedFuture("redis offline queue down");
            }

            @Override
            public Future<List<OfflineMessage>> drain(String clientId) {
                return Future.succeededFuture(Collections.emptyList());
            }

            @Override
            public Future<Void> clear(String clientId) {
                return Future.succeededFuture();
            }
        };

        PublishHandler handler = new PublishHandler(
                sessionManager, subscriptionManager, new LocalRetainMessageStore(), null,
                new NoOpAclProvider(), delivery, failingOfflineStore, null);

        TestMqttEndpoint pubEp = new TestMqttEndpoint("pub-offline-fail", false);
        ClientSession pubSession = sessionManager.createSession("pub-offline-fail", false).result();
        pubSession.setEndpoint(pubEp.endpoint());

        MqttPublishMessage qos1 = TestMqttEndpoint.createPublishMessage(
                "orders/new", "order-1", MqttQoS.AT_LEAST_ONCE, false, false, 201);
        MqttPublishMessage qos2 = TestMqttEndpoint.createPublishMessage(
                "orders/new", "order-2", MqttQoS.EXACTLY_ONCE, false, false, 202);

        handler.handle(pubEp.endpoint(), pubSession, qos1)
                .recover(err -> {
                    ctx.verify(() -> assertTrue(pubEp.sentPubacks.isEmpty(),
                            "PUBACK must be withheld when OfflineMessageStore fails"));
                    return handler.handle(pubEp.endpoint(), pubSession, qos2);
                })
                .onComplete(ctx.failing(err -> ctx.verify(() -> {
                    assertTrue(pubEp.sentPubrecs.isEmpty(),
                            "PUBREC must be withheld when OfflineMessageStore fails");
                    assertFalse(pubSession.getInboundQoS2().contains(202),
                            "inboundQoS2 entry must be rolled back when OfflineMessageStore fails");
                    ctx.completeNow();
                })));
    }

    @Test
    void failingClusterRouterWithholdsPubAckAndPubRec(Vertx vertx, VertxTestContext ctx) {
        AppConfig config = testConfig();
        LocalSessionManager sessionManager = new LocalSessionManager();
        SubscriptionManager subscriptionManager = SubscriptionManager.create(vertx);
        OutboundMessageDelivery delivery = new OutboundMessageDelivery(sessionManager, config);

        ClusterMessageRouter failingCluster = new ClusterMessageRouter(vertx, sessionManager, config) {
            @Override
            public Future<Void> broadcastToCluster(String topic, byte[] payload, int qos, boolean retain,
                    String sourceClientId) {
                return Future.failedFuture("cluster broadcast failure");
            }
        };

        PublishHandler handler = new PublishHandler(
                sessionManager, subscriptionManager, new LocalRetainMessageStore(), failingCluster,
                new NoOpAclProvider(), delivery, null, null);

        TestMqttEndpoint pubEp = new TestMqttEndpoint("pub-cluster-fail", false);
        ClientSession pubSession = sessionManager.createSession("pub-cluster-fail", false).result();
        pubSession.setEndpoint(pubEp.endpoint());

        MqttPublishMessage qos1 = TestMqttEndpoint.createPublishMessage(
                "cluster/topic", "hello", MqttQoS.AT_LEAST_ONCE, false, false, 301);
        MqttPublishMessage qos2 = TestMqttEndpoint.createPublishMessage(
                "cluster/topic", "hello2", MqttQoS.EXACTLY_ONCE, false, false, 302);

        handler.handle(pubEp.endpoint(), pubSession, qos1)
                .recover(err -> {
                    ctx.verify(() -> assertTrue(pubEp.sentPubacks.isEmpty(),
                            "PUBACK must be withheld when ClusterMessageRouter fails"));
                    return handler.handle(pubEp.endpoint(), pubSession, qos2);
                })
                .onComplete(ctx.failing(err -> ctx.verify(() -> {
                    assertTrue(pubEp.sentPubrecs.isEmpty(),
                            "PUBREC must be withheld when ClusterMessageRouter fails");
                    assertFalse(pubSession.getInboundQoS2().contains(302));
                    ctx.completeNow();
                })));
    }

    @Test
    void failingKafkaPublisherWithholdsPubAckAndPubRec(Vertx vertx, VertxTestContext ctx) {
        AppConfig config = testConfig();
        LocalSessionManager sessionManager = new LocalSessionManager();
        SubscriptionManager subscriptionManager = SubscriptionManager.create(vertx);
        OutboundMessageDelivery delivery = new OutboundMessageDelivery(sessionManager, config);

        KafkaPublisher failingKafka = new KafkaPublisher(vertx, config, null) {
            @Override
            public Future<Void> publish(String clientId, String mqttTopic, Buffer payload) {
                return Future.failedFuture("kafka broker unavailable");
            }
        };

        PublishHandler handler = new PublishHandler(
                sessionManager, subscriptionManager, new LocalRetainMessageStore(), null,
                new NoOpAclProvider(), delivery, null, failingKafka);

        TestMqttEndpoint pubEp = new TestMqttEndpoint("pub-kafka-fail", false);
        ClientSession pubSession = sessionManager.createSession("pub-kafka-fail", false).result();
        pubSession.setEndpoint(pubEp.endpoint());

        MqttPublishMessage qos1 = TestMqttEndpoint.createPublishMessage(
                "kafka/events", "evt1", MqttQoS.AT_LEAST_ONCE, false, false, 401);
        MqttPublishMessage qos2 = TestMqttEndpoint.createPublishMessage(
                "kafka/events", "evt2", MqttQoS.EXACTLY_ONCE, false, false, 402);

        handler.handle(pubEp.endpoint(), pubSession, qos1)
                .recover(err -> {
                    ctx.verify(() -> assertTrue(pubEp.sentPubacks.isEmpty(),
                            "PUBACK must be withheld when KafkaPublisher fails"));
                    return handler.handle(pubEp.endpoint(), pubSession, qos2);
                })
                .onComplete(ctx.failing(err -> ctx.verify(() -> {
                    assertTrue(pubEp.sentPubrecs.isEmpty(),
                            "PUBREC must be withheld when KafkaPublisher fails");
                    assertFalse(pubSession.getInboundQoS2().contains(402));
                    failingKafka.close();
                    ctx.completeNow();
                })));
    }

    @Test
    void failingLocalRoutingSessionLookupAndAclCheckWithholdPubAck(Vertx vertx, VertxTestContext ctx) {
        AppConfig config = testConfig();
        SubscriptionManager subscriptionManager = SubscriptionManager.create(vertx);

        AtomicBoolean failSessionLookup = new AtomicBoolean(true);
        LocalSessionManager sessionManager = new LocalSessionManager() {
            @Override
            public Future<Optional<ClientSession>> getSession(String clientId) {
                if (failSessionLookup.get() && "sub-local".equals(clientId)) {
                    return Future.failedFuture("session store lookup failed");
                }
                return super.getSession(clientId);
            }
        };

        AtomicBoolean failSubAcl = new AtomicBoolean(false);
        AclProvider aclProvider = new NoOpAclProvider() {
            @Override
            public Future<Boolean> checkPermission(String clientId, String username, String action, String topic) {
                if (failSubAcl.get() && AclProvider.ACTION_SUBSCRIBE.equals(action)) {
                    return Future.failedFuture("acl backend timeout");
                }
                return Future.succeededFuture(true);
            }
        };

        OutboundMessageDelivery delivery = new OutboundMessageDelivery(sessionManager, config);
        PublishHandler handler = new PublishHandler(
                sessionManager, subscriptionManager, new LocalRetainMessageStore(), null,
                aclProvider, delivery, null, null);

        TestMqttEndpoint pubEp = new TestMqttEndpoint("pub-route-fail", false);
        ClientSession pubSession = sessionManager.createSession("pub-route-fail", false).result();
        pubSession.setEndpoint(pubEp.endpoint());

        TestMqttEndpoint subEp = new TestMqttEndpoint("sub-local", true);
        ClientSession subSession = sessionManager.createSession("sub-local", true).result();
        subSession.setEndpoint(subEp.endpoint());
        subscriptionManager.addSubscription("sub-local", "room/temp", 1);

        MqttPublishMessage msg1 = TestMqttEndpoint.createPublishMessage(
                "room/temp", "20", MqttQoS.AT_LEAST_ONCE, false, false, 501);
        MqttPublishMessage msg2 = TestMqttEndpoint.createPublishMessage(
                "room/temp", "21", MqttQoS.AT_LEAST_ONCE, false, false, 502);

        handler.handle(pubEp.endpoint(), pubSession, msg1)
                .recover(err -> {
                    ctx.verify(() -> assertTrue(pubEp.sentPubacks.isEmpty(),
                            "PUBACK must be withheld when local session lookup fails"));
                    failSessionLookup.set(false);
                    failSubAcl.set(true);
                    return handler.handle(pubEp.endpoint(), pubSession, msg2);
                })
                .onComplete(ctx.failing(err -> ctx.verify(() -> {
                    assertTrue(pubEp.sentPubacks.isEmpty(),
                            "PUBACK must be withheld when local subscriber ACL check fails");
                    ctx.completeNow();
                })));
    }

    @Test
    void failingSaveInboundQoS2WithholdsPubRecRollsBackAndAllowsRetry(Vertx vertx, VertxTestContext ctx) {
        AppConfig config = testConfig();
        SubscriptionManager subscriptionManager = SubscriptionManager.create(vertx);

        AtomicBoolean failSave = new AtomicBoolean(true);
        LocalSessionManager sessionManager = new LocalSessionManager() {
            @Override
            public Future<Void> saveInboundQoS2(String clientId, int messageId) {
                if (failSave.get()) {
                    return Future.failedFuture("redis saveInboundQoS2 failed");
                }
                return Future.succeededFuture();
            }
        };

        OutboundMessageDelivery delivery = new OutboundMessageDelivery(sessionManager, config);
        PublishHandler handler = new PublishHandler(
                sessionManager, subscriptionManager, new LocalRetainMessageStore(), null,
                new NoOpAclProvider(), delivery, null, null);

        TestMqttEndpoint pubEp = new TestMqttEndpoint("pub-qos2-retry", false);
        ClientSession pubSession = sessionManager.createSession("pub-qos2-retry", false).result();
        pubSession.setEndpoint(pubEp.endpoint());

        TestMqttEndpoint subEp = new TestMqttEndpoint("sub-qos2-retry", true);
        ClientSession subSession = sessionManager.createSession("sub-qos2-retry", true).result();
        subSession.setEndpoint(subEp.endpoint());
        subscriptionManager.addSubscription("sub-qos2-retry", "critical/data", 2);

        MqttPublishMessage firstAttempt = TestMqttEndpoint.createPublishMessage(
                "critical/data", "payload-1", MqttQoS.EXACTLY_ONCE, false, false, 77);
        MqttPublishMessage retryAttempt = TestMqttEndpoint.createPublishMessage(
                "critical/data", "payload-1", MqttQoS.EXACTLY_ONCE, true, false, 77);

        handler.handle(pubEp.endpoint(), pubSession, firstAttempt)
                .recover(err -> {
                    ctx.verify(() -> {
                        assertTrue(pubEp.sentPubrecs.isEmpty(),
                                "PUBREC must not be sent when saveInboundQoS2 fails");
                        assertFalse(pubSession.getInboundQoS2().contains(77),
                                "messageId must be rolled back from session.inboundQoS2");
                        assertTrue(subEp.sentPublishes.isEmpty(),
                                "publishInternal must not run when saveInboundQoS2 fails");
                    });
                    // Now persistence recovers and client retransmits with the same messageId
                    failSave.set(false);
                    return handler.handle(pubEp.endpoint(), pubSession, retryAttempt);
                })
                .onComplete(ctx.succeeding(v -> ctx.verify(() -> {
                    assertEquals(List.of(77), pubEp.sentPubrecs,
                            "Retry with same messageId must succeed and send PUBREC");
                    assertTrue(pubSession.getInboundQoS2().contains(77),
                            "messageId must be tracked in session.inboundQoS2 after successful retry");
                    assertEquals(1, subEp.sentPublishes.size(),
                            "Subscriber must receive the retried QoS 2 message once");
                    assertEquals("payload-1", new String(subEp.sentPublishes.get(0).payload(), StandardCharsets.UTF_8));
                    ctx.completeNow();
                })));
    }

    @Test
    void disconnectedEndpointBeforePipelineCompletesSkipsAckWithoutException(Vertx vertx, VertxTestContext ctx) {
        AppConfig config = testConfig();
        LocalSessionManager sessionManager = new LocalSessionManager();
        SubscriptionManager subscriptionManager = SubscriptionManager.create(vertx);
        OutboundMessageDelivery delivery = new OutboundMessageDelivery(sessionManager, config);

        Promise<Void> retainPromise = Promise.promise();
        RetainMessageStore delayedRetain = new LocalRetainMessageStore() {
            @Override
            public Future<Void> store(String topic, Buffer payload, int qos) {
                return retainPromise.future();
            }
        };

        PublishHandler handler = new PublishHandler(
                sessionManager, subscriptionManager, delayedRetain, null,
                new NoOpAclProvider(), delivery, null, null);

        TestMqttEndpoint pubEp = new TestMqttEndpoint("pub-disconnect-midflight", false);
        ClientSession pubSession = sessionManager.createSession("pub-disconnect-midflight", false).result();
        pubSession.setEndpoint(pubEp.endpoint());

        MqttPublishMessage qos1Msg = TestMqttEndpoint.createPublishMessage(
                "disconnect/test", "data", MqttQoS.AT_LEAST_ONCE, false, true, 88);

        Future<Void> publishFuture = handler.handle(pubEp.endpoint(), pubSession, qos1Msg);

        // Client disconnects while retain write is still in flight
        pubEp.setConnected(false);
        retainPromise.complete();

        publishFuture.onComplete(ctx.succeeding(v -> ctx.verify(() -> {
            assertTrue(pubEp.sentPubacks.isEmpty(),
                    "Disconnected endpoint must skip sending PUBACK without throwing");
            ctx.completeNow();
        })));
    }

    @Test
    void aclDeniedQos1AndQos2StillSendAckWithoutRouting(Vertx vertx, VertxTestContext ctx) {
        AppConfig config = testConfig();
        LocalSessionManager sessionManager = new LocalSessionManager();
        SubscriptionManager subscriptionManager = SubscriptionManager.create(vertx);
        OutboundMessageDelivery delivery = new OutboundMessageDelivery(sessionManager, config);

        AclProvider denyPublishAcl = new NoOpAclProvider() {
            @Override
            public Future<Boolean> checkPermission(String clientId, String username, String action, String topic) {
                return Future.succeededFuture(!AclProvider.ACTION_PUBLISH.equals(action));
            }
        };

        PublishHandler handler = new PublishHandler(
                sessionManager, subscriptionManager, new LocalRetainMessageStore(), null,
                denyPublishAcl, delivery, null, null);

        TestMqttEndpoint pubEp = new TestMqttEndpoint("pub-denied", false);
        ClientSession pubSession = sessionManager.createSession("pub-denied", false).result();
        pubSession.setEndpoint(pubEp.endpoint());

        TestMqttEndpoint subEp = new TestMqttEndpoint("sub-denied", true);
        ClientSession subSession = sessionManager.createSession("sub-denied", true).result();
        subSession.setEndpoint(subEp.endpoint());
        subscriptionManager.addSubscription("sub-denied", "secret/#", 2);

        MqttPublishMessage qos1 = TestMqttEndpoint.createPublishMessage(
                "secret/a", "x", MqttQoS.AT_LEAST_ONCE, false, false, 91);
        MqttPublishMessage qos2 = TestMqttEndpoint.createPublishMessage(
                "secret/b", "y", MqttQoS.EXACTLY_ONCE, false, false, 92);

        handler.handle(pubEp.endpoint(), pubSession, qos1)
                .compose(v -> handler.handle(pubEp.endpoint(), pubSession, qos2))
                .onComplete(ctx.succeeding(v -> ctx.verify(() -> {
                    assertEquals(List.of(91), pubEp.sentPubacks);
                    assertEquals(List.of(92), pubEp.sentPubrecs);
                    assertTrue(subEp.sentPublishes.isEmpty(), "ACL denied publishes must not be routed");
                    ctx.completeNow();
                })));
    }

    @Test
    void offlineReplayForcesRetainFalseForNewAndPreExistingRetainedRecords(Vertx vertx, VertxTestContext ctx) {
        AppConfig config = testConfig();
        LocalSessionManager sessionManager = new LocalSessionManager();
        SubscriptionManager subscriptionManager = SubscriptionManager.create(vertx);
        List<OfflineMessage> capturedEnqueued = new CopyOnWriteArrayList<>();

        LocalOfflineMessageStore offlineStore = new LocalOfflineMessageStore(100) {
            @Override
            public Future<Void> enqueue(String clientId, OfflineMessage message) {
                capturedEnqueued.add(message);
                return super.enqueue(clientId, message);
            }
        };

        PublishHandler publishHandler = new PublishHandler(
                vertx, sessionManager, subscriptionManager, config,
                new LocalRetainMessageStore(), null, new NoOpAclProvider(), null, offlineStore);
        DisconnectHandler disconnectHandler = new DisconnectHandler(
                vertx, sessionManager, subscriptionManager, publishHandler);
        ConnectHandler connectHandler = new ConnectHandler(
                vertx, sessionManager, subscriptionManager, config, new NoOpAuthProvider(), offlineStore);

        ConcurrentHashMap<String, ClientSession> localSessions = new ConcurrentHashMap<>();
        TestMqttEndpoint ep1 = new TestMqttEndpoint("persist-retain-sub", false);
        TestMqttEndpoint ep2 = new TestMqttEndpoint("persist-retain-sub", false);

        connectHandler.handle(ep1.endpoint(), localSessions)
                .compose(s1 -> {
                    subscriptionManager.addSubscription("persist-retain-sub", "status/#", 2);
                    s1.addSubscription("status/#", 2);
                    return disconnectHandler.handle(ep1.endpoint(), s1, false);
                })
                // Publish a retained QoS 1 message while subscriber is offline
                .compose(v -> publishHandler.publishInternal("pub-1", "status/dev1", Buffer.buffer("online"),
                        MqttQoS.AT_LEAST_ONCE, true))
                // Also inject a pre-existing legacy OfflineMessage record with retain=true
                .compose(v -> offlineStore.enqueue("persist-retain-sub", OfflineMessage.builder()
                        .topic("status/legacy")
                        .payload("legacy-retained".getBytes(StandardCharsets.UTF_8))
                        .qos(1)
                        .retain(true)
                        .timestamp(System.currentTimeMillis())
                        .build()))
                // Reconnect persistent subscriber
                .compose(v -> connectHandler.handle(ep2.endpoint(), localSessions))
                .onComplete(ctx.succeeding(restored -> vertx.setTimer(50, id -> {
                    ctx.verify(() -> {
                        assertEquals(2, capturedEnqueued.size());
                        assertFalse(capturedEnqueued.get(0).isRetain(),
                                "Newly enqueued OfflineMessage must store retain=false");
                        assertTrue(capturedEnqueued.get(1).isRetain(),
                                "Pre-existing legacy record should have retain=true in store");

                        assertEquals(2, ep2.sentPublishes.size(),
                                "Both offline messages must be drained on reconnect");
                        assertEquals("status/dev1", ep2.sentPublishes.get(0).topic());
                        assertFalse(ep2.sentPublishes.get(0).retain(),
                                "Drained message originally published with retain=true must be delivered with retain=false");
                        assertEquals("status/legacy", ep2.sentPublishes.get(1).topic());
                        assertFalse(ep2.sentPublishes.get(1).retain(),
                                "Drained pre-existing OfflineMessage with retain=true must be delivered with retain=false");
                    });
                    ctx.completeNow();
                })));
    }
}
