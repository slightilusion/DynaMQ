package org.dynabot.subscription;

import io.netty.handler.codec.mqtt.MqttQoS;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import io.vertx.mqtt.MqttEndpoint;
import io.vertx.mqtt.MqttTopicSubscription;
import io.vertx.mqtt.messages.MqttSubscribeMessage;
import org.dynabot.TestConfigs;
import org.dynabot.acl.AclProvider;
import org.dynabot.acl.SimpleAclProvider;
import org.dynabot.config.AppConfig;
import org.dynabot.metrics.MetricsVerticle;
import org.dynabot.mqtt.delivery.OutboundMessageDelivery;
import org.dynabot.mqtt.handler.SubscribeHandler;
import org.dynabot.retain.LocalRetainMessageStore;
import org.dynabot.session.ClientSession;
import org.dynabot.session.LocalSessionManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(VertxExtension.class)
class SharedSubscriptionAndCapTest {

    @BeforeEach
    void setUp() {
        MetricsVerticle.resetInMemoryMetrics();
    }

    @Test
    void parsesValidAndRejectsMalformedSharedSubscriptionFilters() {
        assertFalse(SharedSubscription.isSharedFilter("sensors/temp"));
        assertTrue(SharedSubscription.isSharedFilter("$share/workers/sensors/+"));

        Optional<SharedSubscription> parsed = SharedSubscription.parse("$share/workers/sensors/+/temp");
        assertTrue(parsed.isPresent());
        assertEquals("workers", parsed.get().getGroup());
        assertEquals("sensors/+/temp", parsed.get().getTopicFilter());

        // Malformed shared filters per MQTT 5.0 §4.8.2
        assertTrue(SharedSubscription.parse("$share/").isEmpty());
        assertTrue(SharedSubscription.parse("$share//sensors/temp").isEmpty());
        assertTrue(SharedSubscription.parse("$share/workers/").isEmpty());
        assertTrue(SharedSubscription.parse("$share/workers").isEmpty());
        assertTrue(SharedSubscription.parse("$share/bad+group/sensors/temp").isEmpty());
        assertTrue(SharedSubscription.parse("$share/bad#group/sensors/temp").isEmpty());
        assertTrue(SharedSubscription.parse("$share/workers/sensors/#/invalid").isEmpty());
    }

    @Test
    void dispatchesSharedSubscriptionsRoundRobinPerGroupAndPreservesNormalSubscribers(Vertx vertx) {
        SubscriptionManager manager = SubscriptionManager.create(vertx);

        // Two workers in groupA, one worker in groupB, one normal subscriber
        manager.addSubscription("worker-1", "$share/groupA/jobs/#", 1);
        manager.addSubscription("worker-2", "$share/groupA/jobs/#", 1);
        manager.addSubscription("audit-1", "$share/groupB/jobs/#", 0);
        manager.addSubscription("monitor-1", "jobs/#", 0);

        Map<String, Integer> groupACounts = new HashMap<>();
        int totalPublishes = 10;
        for (int i = 0; i < totalPublishes; i++) {
            Map<String, Integer> matched = manager.findMatchingSubscribers("jobs/task-" + i);
            // Normal subscriber and groupB always receive it
            assertTrue(matched.containsKey("monitor-1"));
            assertTrue(matched.containsKey("audit-1"));

            // Exactly ONE member of groupA receives each message
            boolean w1 = matched.containsKey("worker-1");
            boolean w2 = matched.containsKey("worker-2");
            assertTrue(w1 ^ w2, "Exactly one member of groupA must receive each message");
            String winner = w1 ? "worker-1" : "worker-2";
            groupACounts.merge(winner, 1, Integer::sum);
        }

        assertEquals(5, groupACounts.get("worker-1"), "Round-robin should split evenly across worker-1");
        assertEquals(5, groupACounts.get("worker-2"), "Round-robin should split evenly across worker-2");

        // Shared subscriptions must not be returned by findPersistedMatchingSubscribers for offline clients
        manager.addSubscription("offline-normal", "jobs/#", 0);
        manager.addSubscription("offline-shared", "$share/groupA/jobs/#", 1);
        manager.removeAllSubscriptions("offline-normal", false);
        manager.removeAllSubscriptions("offline-shared", false);
        Map<String, Integer> persisted = manager.findPersistedMatchingSubscribers("jobs/task-0").result();
        assertTrue(persisted.containsKey("offline-normal"));
        assertFalse(persisted.containsKey("offline-shared"));

        // Removing worker-1 routes all groupA messages to worker-2
        manager.removeSubscription("worker-1", "$share/groupA/jobs/#");
        for (int i = 0; i < 4; i++) {
            Map<String, Integer> matched = manager.findMatchingSubscribers("jobs/after-remove");
            assertFalse(matched.containsKey("worker-1"));
            assertTrue(matched.containsKey("worker-2"));
        }

        // Removing all subscriptions for worker-2 cleans up groupA completely
        manager.removeAllSubscriptions("worker-2");
        Map<String, Integer> afterAllRemoved = manager.findMatchingSubscribers("jobs/after-all");
        assertFalse(afterAllRemoved.containsKey("worker-2"));
        assertTrue(afterAllRemoved.containsKey("monitor-1"));
    }

    @Test
    void subscribeHandlerEnforcesPerClientCapAndHandlesSharedFiltersAndAcl(Vertx vertx, VertxTestContext ctx) {
        JsonObject root = new JsonObject().put("dynamq", new JsonObject()
                .put("mqtt", new JsonObject().put("max-subscriptions-per-client", 2))
                .put("acl", new JsonObject()
                        .put("enabled", true)
                        .put("provider", "simple")
                        .put("default-allow", true)
                        .put("rules", new JsonArray().add(new JsonObject()
                                .put("id", "deny-secret")
                                .put("action", "subscribe")
                                .put("topic", "secret/#")
                                .put("allow", false)
                                .put("priority", 100)))));
        AppConfig config = new AppConfig(TestConfigs.withTestSecurity(root));

        LocalSessionManager sessionManager = new LocalSessionManager();
        SubscriptionManager subscriptionManager = SubscriptionManager.create(vertx, config);
        LocalRetainMessageStore retainStore = new LocalRetainMessageStore(config);
        retainStore.store("jobs/1", Buffer.buffer("retained-job"), 1);
        retainStore.store("normal/1", Buffer.buffer("retained-normal"), 1);

        OutboundMessageDelivery delivery = new OutboundMessageDelivery(sessionManager, config);
        AclProvider aclProvider = new SimpleAclProvider(config);
        SubscribeHandler handler = new SubscribeHandler(
                vertx, sessionManager, subscriptionManager, retainStore, aclProvider, delivery);

        List<String> publishedTopics = new CopyOnWriteArrayList<>();
        List<List<MqttQoS>> subacks = new CopyOnWriteArrayList<>();
        MqttEndpoint endpoint = fakeEndpoint("sub-cap-client", publishedTopics, subacks);
        ClientSession session = ClientSession.builder()
                .clientId("sub-cap-client")
                .cleanSession(true)
                .endpoint(endpoint)
                .build();
        session.ensureInitialized();

        // 1) Shared subscription to allowed topic (slot 1), shared to ACL-denied topic, malformed shared,
        //    normal allowed topic (slot 2), and 3rd topic exceeding cap=2
        MqttSubscribeMessage msg = fakeSubscribeMessage(10, List.of(
                topicSub("$share/workers/jobs/#", MqttQoS.AT_LEAST_ONCE),
                topicSub("$share/workers/secret/#", MqttQoS.AT_MOST_ONCE),
                topicSub("$share/bad+grp/jobs/#", MqttQoS.AT_MOST_ONCE),
                topicSub("normal/#", MqttQoS.AT_MOST_ONCE),
                topicSub("overflow/topic", MqttQoS.AT_MOST_ONCE)
        ));

        handler.handle(endpoint, session, msg);

        vertx.setTimer(100, id -> ctx.verify(() -> {
            assertEquals(1, subacks.size());
            List<MqttQoS> grants = subacks.get(0);
            assertEquals(5, grants.size());
            assertEquals(MqttQoS.AT_LEAST_ONCE, grants.get(0), "Valid shared subscription should succeed");
            assertEquals(MqttQoS.FAILURE, grants.get(1), "ACL-denied shared subscription must fail");
            assertEquals(MqttQoS.FAILURE, grants.get(2), "Malformed shared subscription must fail");
            assertEquals(MqttQoS.AT_MOST_ONCE, grants.get(3), "Second valid subscription within cap=2 should succeed");
            assertEquals(MqttQoS.FAILURE, grants.get(4), "Subscription exceeding maxSubscriptionsPerClient=2 must fail");

            assertTrue(MetricsVerticle.getRejectedSubscriptions() >= 1,
                    "Rejected subscription counter must increment when cap is exceeded");

            // Retained message should be replayed for normal/#, but NOT for $share/workers/jobs/#
            assertTrue(publishedTopics.contains("normal/1"), "Normal subscription must receive retained replay");
            assertFalse(publishedTopics.contains("jobs/1"), "Shared subscription must NOT receive retained replay");

            // Idempotent re-subscribe to an existing filter must still succeed even at cap=2
            MqttSubscribeMessage resubMsg = fakeSubscribeMessage(11, List.of(
                    topicSub("normal/#", MqttQoS.AT_LEAST_ONCE)
            ));
            handler.handle(endpoint, session, resubMsg);
            vertx.setTimer(50, id2 -> ctx.verify(() -> {
                assertEquals(2, subacks.size());
                assertEquals(List.of(MqttQoS.AT_LEAST_ONCE), subacks.get(1),
                        "Idempotent re-subscribe to existing filter should succeed even at cap");
                ctx.completeNow();
            }));
        }));
    }

    private static MqttTopicSubscription topicSub(String filter, MqttQoS qos) {
        return (MqttTopicSubscription) Proxy.newProxyInstance(
                MqttTopicSubscription.class.getClassLoader(),
                new Class<?>[]{MqttTopicSubscription.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "topicName" -> filter;
                    case "qualityOfService" -> qos;
                    default -> null;
                });
    }

    private static MqttSubscribeMessage fakeSubscribeMessage(int messageId, List<MqttTopicSubscription> subs) {
        return (MqttSubscribeMessage) Proxy.newProxyInstance(
                MqttSubscribeMessage.class.getClassLoader(),
                new Class<?>[]{MqttSubscribeMessage.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "messageId" -> messageId;
                    case "topicSubscriptions" -> subs;
                    default -> null;
                });
    }

    private static MqttEndpoint fakeEndpoint(String clientId, List<String> publishedTopics,
            List<List<MqttQoS>> subacks) {
        return (MqttEndpoint) Proxy.newProxyInstance(
                MqttEndpoint.class.getClassLoader(),
                new Class<?>[]{MqttEndpoint.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "clientIdentifier" -> clientId;
                    case "isConnected" -> true;
                    case "subscribeAcknowledge" -> {
                        @SuppressWarnings("unchecked")
                        List<MqttQoS> qosList = (List<MqttQoS>) args[1];
                        subacks.add(new ArrayList<>(qosList));
                        yield proxy;
                    }
                    case "publish" -> {
                        publishedTopics.add((String) args[0]);
                        yield Future.succeededFuture(1);
                    }
                    default -> null;
                });
    }
}
