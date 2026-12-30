package org.dynabot.mqtt;

import io.netty.handler.codec.mqtt.MqttQoS;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import io.vertx.mqtt.MqttTopicSubscription;
import io.vertx.mqtt.messages.MqttPublishMessage;
import io.vertx.mqtt.messages.MqttSubscribeMessage;
import org.dynabot.acl.NoOpAclProvider;
import org.dynabot.config.AppConfig;
import org.dynabot.kafka.KafkaPublisher;
import org.dynabot.mqtt.delivery.OutboundMessageDelivery;
import org.dynabot.mqtt.handler.PublishHandler;
import org.dynabot.mqtt.handler.SubscribeHandler;
import org.dynabot.retain.LocalRetainMessageStore;
import org.dynabot.session.ClientSession;
import org.dynabot.session.LocalSessionManager;
import org.dynabot.subscription.SubscriptionManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(VertxExtension.class)
class QoSStateMachineTest {

    private AppConfig testConfig(int maxInflight, int maxQueued) {
        JsonObject mqtt = new JsonObject()
                .put("max-inflight-messages", maxInflight)
                .put("max-queued-messages", maxQueued)
                .put("retry-interval-ms", 100L)
                .put("max-retries", 3);
        JsonObject dynamq = new JsonObject()
                .put("mqtt", mqtt)
                .put("redis", new JsonObject().put("enabled", false))
                .put("kafka", new JsonObject().put("enabled", false));
        return new AppConfig(org.dynabot.TestConfigs.withTestSecurity(new JsonObject().put("dynamq", dynamq)));
    }

    @Test
    void inboundQoS2DuplicateDeliversOnceToSubscriberRetainAndKafka(Vertx vertx, VertxTestContext ctx) {
        LocalSessionManager sessionManager = new LocalSessionManager();
        SubscriptionManager subscriptionManager = SubscriptionManager.create(vertx);
        LocalRetainMessageStore retainStore = new LocalRetainMessageStore();
        AppConfig config = testConfig(20, 100);
        OutboundMessageDelivery delivery = new OutboundMessageDelivery(sessionManager, config);

        AtomicInteger kafkaPublishCount = new AtomicInteger(0);
        KafkaPublisher stubKafka = new KafkaPublisher(vertx, config, null) {
            @Override
            public Future<Void> publish(String clientId, String mqttTopic, Buffer payload) {
                kafkaPublishCount.incrementAndGet();
                return Future.succeededFuture();
            }
        };

        PublishHandler publishHandler = new PublishHandler(
                sessionManager, subscriptionManager, retainStore, null,
                new NoOpAclProvider(), delivery, stubKafka);

        TestMqttEndpoint pubEndpoint = new TestMqttEndpoint("pub-1", false);
        TestMqttEndpoint subEndpoint = new TestMqttEndpoint("sub-1", false);

        sessionManager.createSession("pub-1", false).compose(pubSession -> {
            pubSession.setEndpoint(pubEndpoint.endpoint());
            return sessionManager.createSession("sub-1", false).compose(subSession -> {
                subSession.setEndpoint(subEndpoint.endpoint());
                subscriptionManager.addSubscription("sub-1", "sensors/temp", 2);
                subSession.addSubscription("sensors/temp", 2);

                // First QoS 2 PUBLISH (DUP=0, retain=true, messageId=42)
                MqttPublishMessage first = TestMqttEndpoint.createPublishMessage(
                        "sensors/temp", "23.5", MqttQoS.EXACTLY_ONCE, false, true, 42);
                // Duplicate QoS 2 PUBLISH (DUP=1, retain=true, messageId=42)
                MqttPublishMessage duplicate = TestMqttEndpoint.createPublishMessage(
                        "sensors/temp", "23.5", MqttQoS.EXACTLY_ONCE, true, true, 42);

                return publishHandler.handle(pubEndpoint.endpoint(), pubSession, first)
                        .compose(v -> publishHandler.handle(pubEndpoint.endpoint(), pubSession, duplicate))
                        .map(v -> {
                            ctx.verify(() -> {
                                // Both PUBLISH packets answered with PUBREC
                                assertEquals(List.of(42, 42), pubEndpoint.sentPubrecs);
                                // Tracked in inboundQoS2, not outbound pendingQoS2
                                assertTrue(pubSession.getInboundQoS2().contains(42));
                                assertTrue(pubSession.getPendingQoS2().isEmpty());

                                // Delivered to subscriber ONCE with retain=false and tracked in subSession.pendingQoS2
                                assertEquals(1, subEndpoint.sentPublishes.size());
                                TestMqttEndpoint.SentPublish sent = subEndpoint.sentPublishes.get(0);
                                assertEquals("sensors/temp", sent.topic());
                                assertEquals("23.5", new String(sent.payload(), StandardCharsets.UTF_8));
                                assertEquals(2, sent.qos());
                                assertFalse(sent.dup());
                                assertFalse(sent.retain(), "Live forwarded publish must force retain=false");
                                assertTrue(subSession.getPendingQoS2().containsKey(sent.messageId()));
                                assertEquals(ClientSession.DeliveryState.WAIT_PUBREC,
                                        subSession.getPendingQoS2().get(sent.messageId()).getState());

                                // Published to Kafka ONCE
                                assertEquals(1, kafkaPublishCount.get());
                            });
                            stubKafka.close();
                            return null;
                        });
            });
        }).onComplete(ctx.succeedingThenComplete());
    }

    @Test
    void retainedMessageDeliverySetsRetainTrueAndTracksPendingQoS2(Vertx vertx, VertxTestContext ctx) {
        LocalSessionManager sessionManager = new LocalSessionManager();
        SubscriptionManager subscriptionManager = SubscriptionManager.create(vertx);
        LocalRetainMessageStore retainStore = new LocalRetainMessageStore();
        AppConfig config = testConfig(20, 100);
        OutboundMessageDelivery delivery = new OutboundMessageDelivery(sessionManager, config);
        SubscribeHandler subscribeHandler = new SubscribeHandler(
                vertx, sessionManager, subscriptionManager, retainStore, new NoOpAclProvider(), delivery);

        TestMqttEndpoint subEndpoint = new TestMqttEndpoint("late-sub", false);

        retainStore.store("status/device1", Buffer.buffer("online"), 2)
                .compose(v -> sessionManager.createSession("late-sub", false))
                .compose(subSession -> {
                    subSession.setEndpoint(subEndpoint.endpoint());
                    MqttSubscribeMessage subMsg = createSubscribeMessage(7, "status/device1", MqttQoS.EXACTLY_ONCE);
                    return subscribeHandler.handle(subEndpoint.endpoint(), subSession, subMsg)
                            .map(v -> {
                                ctx.verify(() -> {
                                    assertEquals(1, subEndpoint.sentPublishes.size());
                                    TestMqttEndpoint.SentPublish sent = subEndpoint.sentPublishes.get(0);
                                    assertEquals("status/device1", sent.topic());
                                    assertEquals("online", new String(sent.payload(), StandardCharsets.UTF_8));
                                    assertEquals(2, sent.qos());
                                    assertTrue(sent.retain(), "Retained delivery on subscribe must have retain=true");
                                    assertFalse(sent.dup());

                                    ClientSession.PendingMessage pending = subSession.getPendingQoS2().get(sent.messageId());
                                    assertNotNull(pending, "Retained QoS 2 delivery must register pendingQoS2");
                                    assertEquals(ClientSession.DeliveryState.WAIT_PUBREC, pending.getState());
                                    assertTrue(pending.isRetain());
                                });
                                return null;
                            });
                })
                .onComplete(ctx.succeedingThenComplete());
    }

    @Test
    void packetIdAllocationSkipsActiveInflightIdsAndWrapsWithin1To65535() {
        ClientSession session = ClientSession.builder().clientId("id-test").build();
        session.getMessageIdCounter().set(65534);

        // Mark 65535 and 1 as currently inflight
        session.getPendingQoS1().put(65535, ClientSession.PendingMessage.builder().messageId(65535).qos(1).build());
        session.getPendingQoS2().put(1, ClientSession.PendingMessage.builder().messageId(1).qos(2).build());

        int next = session.nextMessageId();
        assertEquals(2, next, "Should skip 65535 (pendingQoS1) and 1 (pendingQoS2) and return 2");
    }

    @Test
    void inflightWindowQueuesExcessMessagesAndDrainsOnAck() {
        LocalSessionManager sessionManager = new LocalSessionManager();
        AppConfig config = testConfig(2, 3);
        OutboundMessageDelivery delivery = new OutboundMessageDelivery(sessionManager, config);

        TestMqttEndpoint ep = new TestMqttEndpoint("window-client", false);
        ClientSession session = ClientSession.builder()
                .clientId("window-client")
                .cleanSession(false)
                .endpoint(ep.endpoint())
                .build();

        // Send 6 QoS 1 messages: 2 sent immediately, 3 queued, 6th dropped due to maxQueuedMessages=3
        for (int i = 1; i <= 6; i++) {
            delivery.deliver(session, "t/" + i, Buffer.buffer("msg-" + i), 1, false);
        }

        assertEquals(2, ep.sentPublishes.size());
        assertEquals(2, session.getPendingQoS1().size());
        assertEquals(3, session.getPendingQueue().size());

        // Simulate PUBACK for first message -> drains 1 queued message
        int firstId = ep.sentPublishes.get(0).messageId();
        session.getPendingQoS1().remove(firstId);
        delivery.drainQueue(session);

        assertEquals(3, ep.sentPublishes.size());
        assertEquals("t/3", ep.sentPublishes.get(2).topic());
        assertEquals(2, session.getPendingQoS1().size());
        assertEquals(2, session.getPendingQueue().size());

        // Acknowledge remaining inflight messages and drain all queued
        for (int i = 1; i < ep.sentPublishes.size(); i++) {
            session.getPendingQoS1().remove(ep.sentPublishes.get(i).messageId());
            delivery.drainQueue(session);
        }
        assertEquals(5, ep.sentPublishes.size());
        assertEquals("t/5", ep.sentPublishes.get(4).topic());
        assertTrue(session.getPendingQueue().isEmpty());
    }

    private MqttSubscribeMessage createSubscribeMessage(int messageId, String topicFilter, MqttQoS qos) {
        MqttTopicSubscription sub = (MqttTopicSubscription) Proxy.newProxyInstance(
                MqttTopicSubscription.class.getClassLoader(),
                new Class<?>[]{MqttTopicSubscription.class},
                (p, method, args) -> switch (method.getName()) {
                    case "topicName" -> topicFilter;
                    case "qualityOfService" -> qos;
                    default -> null;
                });
        return (MqttSubscribeMessage) Proxy.newProxyInstance(
                MqttSubscribeMessage.class.getClassLoader(),
                new Class<?>[]{MqttSubscribeMessage.class},
                (p, method, args) -> switch (method.getName()) {
                    case "messageId" -> messageId;
                    case "topicSubscriptions" -> List.of(sub);
                    default -> null;
                });
    }
}
