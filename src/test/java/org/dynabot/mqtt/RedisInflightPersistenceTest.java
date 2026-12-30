package org.dynabot.mqtt;

import io.netty.handler.codec.mqtt.MqttQoS;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import io.vertx.mqtt.messages.MqttPublishMessage;
import org.dynabot.acl.NoOpAclProvider;
import org.dynabot.auth.NoOpAuthProvider;
import org.dynabot.config.AppConfig;
import org.dynabot.mqtt.delivery.OutboundMessageDelivery;
import org.dynabot.mqtt.handler.ConnectHandler;
import org.dynabot.mqtt.handler.PublishHandler;
import org.dynabot.retain.LocalRetainMessageStore;
import org.dynabot.session.ClientSession;
import org.dynabot.session.RedisSessionManager;
import org.dynabot.subscription.SubscriptionManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(VertxExtension.class)
class RedisInflightPersistenceTest {

    private AppConfig redisConfig(int maxInflight) {
        JsonObject mqtt = new JsonObject()
                .put("session-expiry", 3600)
                .put("max-inflight-messages", maxInflight)
                .put("max-queued-messages", 100);
        JsonObject redis = new JsonObject().put("enabled", true);
        JsonObject cluster = new JsonObject().put("node-name", "node-a");
        return new AppConfig(org.dynabot.TestConfigs.withTestSecurity(new JsonObject().put("dynamq", new JsonObject()
                .put("mqtt", mqtt)
                .put("redis", redis)
                .put("cluster", cluster)
                .put("kafka", new JsonObject().put("enabled", false)))));
    }

    @Test
    void persistentSessionSurvivesRedisNodeRestartAndReplaysInOrder(Vertx vertx, VertxTestContext ctx) {
        InMemoryRedisAPI fakeRedis = new InMemoryRedisAPI();
        AppConfig config = redisConfig(3);

        // Node 1 managers
        RedisSessionManager node1Sessions = new RedisSessionManager(vertx, config, fakeRedis.api());
        OutboundMessageDelivery node1Delivery = new OutboundMessageDelivery(node1Sessions, config);

        TestMqttEndpoint ep1 = new TestMqttEndpoint("persist-client", false);
        String clientId = "persist-client";

        node1Sessions.createSession(clientId, false).compose(session -> {
            session.setEndpoint(ep1.endpoint());
            session.addSubscription("devices/#", 2);

            // 1) Outbound QoS 1 (WAIT_PUBACK)
            node1Delivery.deliver(session, "devices/1", Buffer.buffer("m1"), 1, false);
            // 2) Outbound QoS 2 (WAIT_PUBREC)
            node1Delivery.deliver(session, "devices/2", Buffer.buffer("m2"), 2, false);
            // 3) Outbound QoS 2 transitioned to PUBREC_RECEIVED
            node1Delivery.deliver(session, "devices/3", Buffer.buffer("m3"), 2, false);
            int msg3Id = ep1.sentPublishes.get(2).messageId();
            ClientSession.PendingMessage msg3 = session.getPendingQoS2().get(msg3Id);
            msg3.setState(ClientSession.DeliveryState.PUBREC_RECEIVED);

            // 4) Excess QoS 1 message queued while inflight window (3) is full
            node1Delivery.deliver(session, "devices/4", Buffer.buffer("m4"), 1, false);

            // 5) Inbound QoS 2 packet ID persisted
            session.addInboundQoS2(77);

            // Disconnect session cleanly (persistent)
            session.setEndpoint(null);

            return node1Sessions.savePendingMessage(clientId, msg3)
                    .compose(v -> node1Sessions.saveInboundQoS2(clientId, 77))
                    .compose(v -> node1Sessions.updateSession(session));
        }).compose(v -> {
            // Simulate node restart / failover: brand-new RedisSessionManager with empty localCache
            RedisSessionManager node2Sessions = new RedisSessionManager(vertx, config, fakeRedis.api());
            SubscriptionManager node2Subs = SubscriptionManager.create(vertx);
            OutboundMessageDelivery node2Delivery = new OutboundMessageDelivery(node2Sessions, config);
            ConnectHandler node2Connect = new ConnectHandler(
                    vertx, node2Sessions, node2Subs, config, new NoOpAuthProvider(), node2Delivery);

            TestMqttEndpoint ep2 = new TestMqttEndpoint(clientId, false);
            ConcurrentHashMap<String, ClientSession> localSessions = new ConcurrentHashMap<>();

            return node2Connect.handle(ep2.endpoint(), localSessions).compose(restored -> {
                // Wait one event-loop tick for vertx.runOnContext replay to execute
                io.vertx.core.Promise<Void> p = io.vertx.core.Promise.promise();
                vertx.runOnContext(tick -> {
                    ctx.verify(() -> {
                        assertTrue(ep2.isAccepted());
                        assertTrue(ep2.isSessionPresent(), "Restored persistent session must set sessionPresent=true");

                        // Replayed: m1 (QoS 1 PUBLISH DUP=1), m2 (QoS 2 PUBLISH DUP=1), m3 (PUBREL)
                        assertEquals(2, ep2.sentPublishes.size());
                        assertEquals("devices/1", ep2.sentPublishes.get(0).topic());
                        assertEquals("m1", new String(ep2.sentPublishes.get(0).payload(), StandardCharsets.UTF_8));
                        assertTrue(ep2.sentPublishes.get(0).dup());
                        assertEquals(1, ep2.sentPublishes.get(0).qos());

                        assertEquals("devices/2", ep2.sentPublishes.get(1).topic());
                        assertEquals("m2", new String(ep2.sentPublishes.get(1).payload(), StandardCharsets.UTF_8));
                        assertTrue(ep2.sentPublishes.get(1).dup());
                        assertEquals(2, ep2.sentPublishes.get(1).qos());

                        assertEquals(1, ep2.sentPubrels.size());
                        assertEquals(1, restored.getPendingQueue().size());
                        assertTrue(restored.getInboundQoS2().contains(77));

                        // Verify inbound QoS 2 duplicate (ID 77) is still deduplicated after restart
                        PublishHandler node2Publish = new PublishHandler(
                                node2Sessions, node2Subs, new LocalRetainMessageStore(), null,
                                new NoOpAclProvider(), node2Delivery, null);
                        MqttPublishMessage dupInbound = TestMqttEndpoint.createPublishMessage(
                                "devices/dup", "should-not-route", MqttQoS.EXACTLY_ONCE, true, false, 77);
                        node2Publish.handle(ep2.endpoint(), restored, dupInbound);

                        assertEquals(List.of(77), ep2.sentPubrecs);
                        // No extra publish should have been routed to the client
                        assertEquals(2, ep2.sentPublishes.size());
                    });
                    p.complete();
                });
                return p.future();
            });
        }).onComplete(ctx.succeedingThenComplete());
    }

    @Test
    void cleanSessionReconnectClearsPersistedRedisInflightState(Vertx vertx, VertxTestContext ctx) {
        InMemoryRedisAPI fakeRedis = new InMemoryRedisAPI();
        AppConfig config = redisConfig(10);
        RedisSessionManager sessions = new RedisSessionManager(vertx, config, fakeRedis.api());
        OutboundMessageDelivery delivery = new OutboundMessageDelivery(sessions, config);

        String clientId = "clean-reset-client";
        TestMqttEndpoint ep1 = new TestMqttEndpoint(clientId, false);

        sessions.createSession(clientId, false).compose(session -> {
            session.setEndpoint(ep1.endpoint());
            delivery.deliver(session, "t/a", Buffer.buffer("hello"), 1, false);
            return sessions.saveInboundQoS2(clientId, 99);
        }).compose(v -> {
            // Reconnect with cleanSession=true
            return sessions.createSession(clientId, true);
        }).onComplete(ctx.succeeding(freshSession -> ctx.verify(() -> {
            assertFalse(freshSession.isRestored());
            assertTrue(freshSession.getPendingQoS1().isEmpty());
            assertTrue(freshSession.getPendingQoS2().isEmpty());
            assertTrue(freshSession.getInboundQoS2().isEmpty());
            assertFalse(fakeRedis.hasKey("dynamq:inflight:qos1:" + clientId));
            assertFalse(fakeRedis.hasKey("dynamq:inbound:qos2:" + clientId));
            ctx.completeNow();
        })));
    }
}
