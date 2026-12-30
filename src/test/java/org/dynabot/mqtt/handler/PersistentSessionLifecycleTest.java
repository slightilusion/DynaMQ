package org.dynabot.mqtt.handler;

import io.netty.handler.codec.mqtt.MqttProperties;
import io.netty.handler.codec.mqtt.MqttQoS;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import io.vertx.mqtt.MqttEndpoint;
import io.vertx.mqtt.MqttWill;
import org.dynabot.acl.NoOpAclProvider;
import org.dynabot.auth.NoOpAuthProvider;
import org.dynabot.cluster.ClusterMessageRouter;
import org.dynabot.config.AppConfig;
import org.dynabot.retain.LocalRetainMessageStore;
import org.dynabot.session.*;
import org.dynabot.subscription.SubscriptionManager;
import org.dynabot.testutil.InMemoryRedisAPI;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(VertxExtension.class)
class PersistentSessionLifecycleTest {

    private static class PublishedRecord {
        final String topic;
        final String payload;
        final int qos;
        final boolean retain;

        PublishedRecord(String topic, String payload, int qos, boolean retain) {
            this.topic = topic;
            this.payload = payload;
            this.qos = qos;
            this.retain = retain;
        }
    }

    private static class FakeEndpoint {
        final String clientId;
        final boolean cleanSession;
        final MqttWill will;
        final AtomicBoolean connected = new AtomicBoolean(true);
        final AtomicBoolean closed = new AtomicBoolean(false);
        final AtomicBoolean accepted = new AtomicBoolean(false);
        final AtomicBoolean lastSessionPresent = new AtomicBoolean(false);
        final List<PublishedRecord> received = new CopyOnWriteArrayList<>();
        final MqttEndpoint proxy;

        FakeEndpoint(String clientId, boolean cleanSession, MqttWill will) {
            this.clientId = clientId;
            this.cleanSession = cleanSession;
            this.will = will;
            this.proxy = (MqttEndpoint) Proxy.newProxyInstance(
                    MqttEndpoint.class.getClassLoader(),
                    new Class<?>[]{MqttEndpoint.class},
                    (p, method, args) -> {
                        switch (method.getName()) {
                            case "clientIdentifier":
                                return clientId;
                            case "isCleanSession":
                                return cleanSession;
                            case "auth":
                                return null;
                            case "will":
                                return will;
                            case "keepAliveTimeSeconds":
                                return 60;
                            case "isConnected":
                                return connected.get();
                            case "accept":
                                accepted.set(true);
                                if (args != null && args.length == 1 && args[0] instanceof Boolean) {
                                    lastSessionPresent.set((Boolean) args[0]);
                                }
                                return p;
                            case "close":
                                connected.set(false);
                                closed.set(true);
                                return null;
                            case "publish":
                                String topic = (String) args[0];
                                Buffer payload = (Buffer) args[1];
                                MqttQoS qos = (MqttQoS) args[2];
                                boolean retain = (Boolean) args[4];
                                received.add(new PublishedRecord(topic, payload.toString(), qos.value(), retain));
                                return Future.succeededFuture(0);
                            case "toString":
                                return "FakeEndpoint(" + clientId + ")";
                            default:
                                return null;
                        }
                    });
        }
    }

    private AppConfig createConfig(String nodeName, boolean redisEnabled, boolean clusterEnabled) {
        return new AppConfig(org.dynabot.TestConfigs.withTestSecurity(new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("cluster", new JsonObject()
                                .put("enabled", clusterEnabled)
                                .put("node-name", nodeName))
                        .put("mqtt", new JsonObject()
                                .put("keep-alive-max", 300)
                                .put("session-expiry", 3600)
                                .put("offline-queue-max-size", 100))
                        .put("redis", new JsonObject().put("enabled", redisEnabled))
                        .put("kafka", new JsonObject().put("enabled", false)))));
    }

    @Test
    void abnormalDisconnectPublishesWillToLocalSubscribersClusterAndRetainStore(Vertx vertx, VertxTestContext ctx) {
        AppConfig config = createConfig("node-1", false, true);
        LocalSessionManager sessionManager = new LocalSessionManager();
        SubscriptionManager subscriptionManager = SubscriptionManager.create(vertx);
        LocalRetainMessageStore retainStore = new LocalRetainMessageStore();
        ClusterMessageRouter clusterRouter = new ClusterMessageRouter(vertx, sessionManager, config);

        List<JsonObject> clusterBroadcasts = new CopyOnWriteArrayList<>();
        vertx.eventBus().<JsonObject>consumer("dynamq.cluster.broadcast", msg -> clusterBroadcasts.add(msg.body()));

        PublishHandler publishHandler = new PublishHandler(
                vertx, sessionManager, subscriptionManager, config,
                retainStore, clusterRouter, new NoOpAclProvider(), null, (OfflineMessageStore) null);
        DisconnectHandler disconnectHandler = new DisconnectHandler(
                vertx, sessionManager, subscriptionManager, publishHandler);

        // Monitor client subscribed to status topic
        FakeEndpoint monitorEp = new FakeEndpoint("monitor", true, null);
        // Device client with retained Last Will
        MqttWill will = new MqttWill(true, "devices/dev1/status",
                Buffer.buffer("offline"), 1, true, MqttProperties.NO_PROPERTIES);
        FakeEndpoint deviceEp = new FakeEndpoint("dev1", false, will);

        ConcurrentHashMap<String, ClientSession> localSessions = new ConcurrentHashMap<>();
        ConnectHandler connectHandler = new ConnectHandler(
                vertx, sessionManager, subscriptionManager, config, new NoOpAuthProvider(), (OfflineMessageStore) null);

        connectHandler.handle(monitorEp.proxy, localSessions)
                .compose(monSession -> {
                    subscriptionManager.addSubscription("monitor", "devices/+/status", 1);
                    monSession.addSubscription("devices/+/status", 1);
                    return connectHandler.handle(deviceEp.proxy, localSessions);
                })
                .compose(devSession -> disconnectHandler.handle(deviceEp.proxy, devSession, true))
                .compose(v -> retainStore.get("devices/dev1/status"))
                .onComplete(ctx.succeeding(optRetained -> {
                    vertx.setTimer(50, id -> {
                        ctx.verify(() -> {
                            // Local subscriber received LWT
                            assertEquals(1, monitorEp.received.size(), "Local subscriber should receive LWT");
                            assertEquals("devices/dev1/status", monitorEp.received.get(0).topic);
                            assertEquals("offline", monitorEp.received.get(0).payload);
                            assertFalse(monitorEp.received.get(0).retain,
                                    "Live LWT delivery to already-subscribed client must have retain=false");

                            // Retain store updated
                            assertTrue(optRetained.isPresent(), "Retained LWT must be stored in RetainMessageStore");
                            assertEquals("offline", optRetained.get().getPayloadAsBuffer().toString());

                            // Cluster broadcast received LWT
                            assertEquals(1, clusterBroadcasts.size(), "Cluster should receive LWT broadcast");
                            assertEquals("devices/dev1/status", clusterBroadcasts.get(0).getString("topic"));
                        });
                        ctx.completeNow();
                    });
                }));
    }

    @Test
    void gracefulDisconnectClearsWillAndDoesNotPublishIt(Vertx vertx, VertxTestContext ctx) {
        AppConfig config = createConfig("node-1", false, false);
        LocalSessionManager sessionManager = new LocalSessionManager();
        SubscriptionManager subscriptionManager = SubscriptionManager.create(vertx);
        LocalRetainMessageStore retainStore = new LocalRetainMessageStore();

        PublishHandler publishHandler = new PublishHandler(
                vertx, sessionManager, subscriptionManager, config,
                retainStore, null, new NoOpAclProvider(), null, (OfflineMessageStore) null);
        DisconnectHandler disconnectHandler = new DisconnectHandler(
                vertx, sessionManager, subscriptionManager, publishHandler);
        ConnectHandler connectHandler = new ConnectHandler(
                vertx, sessionManager, subscriptionManager, config, new NoOpAuthProvider(), (OfflineMessageStore) null);

        FakeEndpoint monitorEp = new FakeEndpoint("monitor-2", true, null);
        MqttWill will = new MqttWill(true, "devices/dev2/status",
                Buffer.buffer("offline"), 1, true, MqttProperties.NO_PROPERTIES);
        FakeEndpoint deviceEp = new FakeEndpoint("dev2", false, will);
        ConcurrentHashMap<String, ClientSession> localSessions = new ConcurrentHashMap<>();

        connectHandler.handle(monitorEp.proxy, localSessions)
                .compose(monSession -> {
                    subscriptionManager.addSubscription("monitor-2", "devices/+/status", 1);
                    return connectHandler.handle(deviceEp.proxy, localSessions);
                })
                .compose(devSession -> disconnectHandler.handle(deviceEp.proxy, devSession, false)
                        .map(v -> devSession))
                .compose(devSession -> retainStore.get("devices/dev2/status").map(opt -> {
                    ctx.verify(() -> {
                        assertNull(devSession.getWillMessage(), "Graceful disconnect must clear WillMessage");
                        assertTrue(monitorEp.received.isEmpty(), "Graceful disconnect must not publish LWT");
                        assertTrue(opt.isEmpty(), "Graceful disconnect must not store retained LWT");
                    });
                    return null;
                }))
                .onComplete(ctx.succeeding(v -> ctx.completeNow()));
    }

    @Test
    void offlineQos1And2MessagesQueueInRedisAndDrainInOrderOnDifferentNode(Vertx vertx, VertxTestContext ctx) {
        InMemoryRedisAPI redis = new InMemoryRedisAPI();
        AppConfig node1Config = createConfig("node-1", true, false);
        AppConfig node2Config = createConfig("node-2", true, false);

        // Node 1 components
        RedisSessionManager node1Sessions = TestSessionFactory.createRedisSessionManager(vertx, node1Config, redis.api());
        RedisOfflineMessageStore node1Offline = TestSessionFactory.createRedisOfflineMessageStore(node1Config, redis.api());
        SubscriptionManager node1Subs = SubscriptionManager.create(vertx);
        node1Subs.setRedis(redis.api());

        PublishHandler node1Publish = new PublishHandler(
                vertx, node1Sessions, node1Subs, node1Config,
                new LocalRetainMessageStore(), null, new NoOpAclProvider(), null, node1Offline);
        DisconnectHandler node1Disconnect = new DisconnectHandler(
                vertx, node1Sessions, node1Subs, node1Publish);
        ConnectHandler node1Connect = new ConnectHandler(
                vertx, node1Sessions, node1Subs, node1Config, new NoOpAuthProvider(), node1Offline);

        // Node 2 components (sharing the same Redis)
        RedisSessionManager node2Sessions = TestSessionFactory.createRedisSessionManager(vertx, node2Config, redis.api());
        RedisOfflineMessageStore node2Offline = TestSessionFactory.createRedisOfflineMessageStore(node2Config, redis.api());
        SubscriptionManager node2Subs = SubscriptionManager.create(vertx);
        node2Subs.setRedis(redis.api());
        ConnectHandler node2Connect = new ConnectHandler(
                vertx, node2Sessions, node2Subs, node2Config, new NoOpAuthProvider(), node2Offline);

        ConcurrentHashMap<String, ClientSession> node1Local = new ConcurrentHashMap<>();
        ConcurrentHashMap<String, ClientSession> node2Local = new ConcurrentHashMap<>();

        FakeEndpoint subEp1 = new FakeEndpoint("iot-sub", false, null);
        FakeEndpoint subEp2 = new FakeEndpoint("iot-sub", false, null);

        // 1. Persistent client connects on node-1, subscribes, and disconnects
        node1Connect.handle(subEp1.proxy, node1Local)
                .compose(session -> {
                    ctx.verify(() -> assertFalse(subEp1.lastSessionPresent.get(),
                            "Initial connect should have sessionPresent=false"));
                    node1Subs.addSubscription("iot-sub", "alerts/#", 2);
                    session.addSubscription("alerts/#", 2);
                    return node1Sessions.updateSession(session).map(session);
                })
                .compose(session -> node1Disconnect.handle(subEp1.proxy, session, false))
                .compose(v -> {
                    ctx.verify(() -> {
                        // Local routing entry removed, but Redis subscription key preserved
                        assertTrue(node1Subs.findMatchingSubscribers("alerts/fire").isEmpty());
                        assertNotNull(redis.getRaw("dynamq:subscriptions:iot-sub"),
                                "Persistent disconnect must preserve dynamq:subscriptions:<clientId> in Redis");
                    });
                    // 2. While offline, publish QoS 0 (should NOT queue), QoS 1, and QoS 2 messages
                    return node1Publish.publishInternal("pub-1", "alerts/noise", Buffer.buffer("ignore-qos0"),
                                    MqttQoS.AT_MOST_ONCE, false)
                            .compose(x -> node1Publish.publishInternal("pub-1", "alerts/temp", Buffer.buffer("msg-1"),
                                    MqttQoS.AT_LEAST_ONCE, false))
                            .compose(x -> node1Publish.publishInternal("pub-1", "alerts/fire", Buffer.buffer("msg-2"),
                                    MqttQoS.EXACTLY_ONCE, false))
                            .compose(x -> node1Publish.publishInternal("pub-1", "alerts/door", Buffer.buffer("msg-3"),
                                    MqttQoS.AT_LEAST_ONCE, false));
                })
                // 3. Reconnect on node-2: restores session, sessionPresent=true, drains offline queue in FIFO order
                .compose(v -> node2Connect.handle(subEp2.proxy, node2Local))
                .onComplete(ctx.succeeding(restored -> {
                    vertx.setTimer(50, id -> {
                        ctx.verify(() -> {
                            assertTrue(subEp2.lastSessionPresent.get(),
                                    "Reconnect must return sessionPresent=true");
                            assertEquals(2, node2Subs.getClientSubscriptionsWithQos("iot-sub").get("alerts/#"),
                                    "Subscriptions must be restored on node-2");
                            assertEquals(3, subEp2.received.size(),
                                    "Only QoS 1 and QoS 2 offline messages should be drained");
                            assertEquals("msg-1", subEp2.received.get(0).payload);
                            assertEquals(1, subEp2.received.get(0).qos);
                            assertEquals("msg-2", subEp2.received.get(1).payload);
                            assertEquals(2, subEp2.received.get(1).qos);
                            assertEquals("msg-3", subEp2.received.get(2).payload);
                            assertEquals(1, subEp2.received.get(2).qos);
                        });
                        ctx.completeNow();
                    });
                }));
    }

    @Test
    void localSessionManagerBackwardCompatibilityOfflineQueueAndTakeover(Vertx vertx, VertxTestContext ctx) {
        AppConfig config = createConfig("local-node", false, false);
        LocalSessionManager sessionManager = new LocalSessionManager();
        LocalOfflineMessageStore offlineStore = new LocalOfflineMessageStore(10);
        SubscriptionManager subscriptionManager = SubscriptionManager.create(vertx);

        PublishHandler publishHandler = new PublishHandler(
                vertx, sessionManager, subscriptionManager, config,
                new LocalRetainMessageStore(), null, new NoOpAclProvider(), null, offlineStore);
        DisconnectHandler disconnectHandler = new DisconnectHandler(
                vertx, sessionManager, subscriptionManager, publishHandler);
        ConnectHandler connectHandler = new ConnectHandler(
                vertx, sessionManager, subscriptionManager, config, new NoOpAuthProvider(), offlineStore);

        ConcurrentHashMap<String, ClientSession> localSessions = new ConcurrentHashMap<>();
        FakeEndpoint ep1 = new FakeEndpoint("local-persist", false, null);
        FakeEndpoint ep2 = new FakeEndpoint("local-persist", false, null);

        connectHandler.handle(ep1.proxy, localSessions)
                .compose(s1 -> {
                    subscriptionManager.addSubscription("local-persist", "events/+", 1);
                    s1.addSubscription("events/+", 1);
                    return disconnectHandler.handle(ep1.proxy, s1, false).map(v -> s1);
                })
                .compose(s1 -> publishHandler.publishInternal("pub", "events/a", Buffer.buffer("hello-local"),
                                MqttQoS.AT_LEAST_ONCE, false)
                        .map(v -> s1))
                .compose(s1 -> connectHandler.handle(ep2.proxy, localSessions)
                        .map(s2 -> {
                            ctx.verify(() -> {
                                assertNotSame(s1, s2, "Restored LocalSessionManager session must be a distinct instance");
                                assertNotEquals(s1.getConnectionId(), s2.getConnectionId());
                                assertTrue(ep2.lastSessionPresent.get());
                                // Removing old session from localSessions must NOT evict new session
                                assertFalse(localSessions.remove("local-persist", s1));
                                assertSame(s2, localSessions.get("local-persist"));
                            });
                            return s2;
                        }))
                .onComplete(ctx.succeeding(s2 -> {
                    vertx.setTimer(50, id -> {
                        ctx.verify(() -> {
                            assertEquals(1, ep2.received.size());
                            assertEquals("hello-local", ep2.received.get(0).payload);
                        });
                        ctx.completeNow();
                    });
                }));
    }

    @Test
    void rapidDuplicateClientTakeoverClosesOldEndpointWithoutEvictingNewSessionOrConnectionKey(
            Vertx vertx, VertxTestContext ctx) {
        InMemoryRedisAPI redis = new InMemoryRedisAPI();
        AppConfig config = createConfig("node-1", true, false);
        RedisSessionManager sessionManager = TestSessionFactory.createRedisSessionManager(vertx, config, redis.api());
        RedisOfflineMessageStore offlineStore = TestSessionFactory.createRedisOfflineMessageStore(config, redis.api());
        SubscriptionManager subscriptionManager = SubscriptionManager.create(vertx);
        subscriptionManager.setRedis(redis.api());
        ConnectHandler connectHandler = new ConnectHandler(
                vertx, sessionManager, subscriptionManager, config, new NoOpAuthProvider(), offlineStore);

        ConcurrentHashMap<String, ClientSession> localSessions = new ConcurrentHashMap<>();
        FakeEndpoint oldEp = new FakeEndpoint("rapid-dup", false, null);
        FakeEndpoint newEp = new FakeEndpoint("rapid-dup", false, null);

        AtomicBoolean oldDisconnected = new AtomicBoolean(false);
        AtomicBoolean newDisconnected = new AtomicBoolean(false);

        connectHandler.handle(oldEp.proxy, localSessions)
                .compose(oldSession -> {
                    // Simulate MqttBrokerVerticle's epoch-guarded kick consumer for old endpoint
                    vertx.eventBus().<JsonObject>consumer("mqtt.disconnect.rapid-dup", msg -> {
                        String targetConnId = msg.body().getString("connectionId");
                        if (targetConnId != null && !targetConnId.equals(oldSession.getConnectionId())) {
                            return;
                        }
                        if (oldDisconnected.compareAndSet(false, true)) {
                            localSessions.remove("rapid-dup", oldSession);
                            oldEp.proxy.close();
                            sessionManager.releaseConnection("rapid-dup", oldSession.getConnectionId());
                        }
                    });

                    // Rapid duplicate clientId reconnect on same node
                    return connectHandler.handle(newEp.proxy, localSessions)
                            .map(newSession -> {
                                // Simulate MqttBrokerVerticle's epoch-guarded kick consumer for new endpoint
                                vertx.eventBus().<JsonObject>consumer("mqtt.disconnect.rapid-dup", msg -> {
                                    String targetConnId = msg.body().getString("connectionId");
                                    if (targetConnId != null && !targetConnId.equals(newSession.getConnectionId())) {
                                        return;
                                    }
                                    if (newDisconnected.compareAndSet(false, true)) {
                                        localSessions.remove("rapid-dup", newSession);
                                        newEp.proxy.close();
                                    }
                                });
                                return new Object[]{oldSession, newSession};
                            });
                })
                .onComplete(ctx.succeeding(pair -> {
                    ClientSession oldSession = (ClientSession) pair[0];
                    ClientSession newSession = (ClientSession) pair[1];
                    vertx.setTimer(50, id -> {
                        ctx.verify(() -> {
                            assertTrue(oldEp.closed.get(), "Old endpoint must be closed by takeover kick");
                            assertFalse(newEp.closed.get(), "New endpoint must remain open");
                            assertTrue(oldDisconnected.get(), "Old disconnect guard should have fired once");
                            assertFalse(newDisconnected.get(), "New disconnect guard must NOT fire on old epoch kick");
                            assertSame(newSession, localSessions.get("rapid-dup"),
                                    "New session must remain in localSessions");
                            assertEquals("node-1:" + newSession.getConnectionId(),
                                    redis.getRaw("dynamq:connection:rapid-dup"),
                                    "New Redis connection key must remain intact");
                            assertNotEquals(oldSession.getConnectionId(), newSession.getConnectionId());
                        });
                        ctx.completeNow();
                    });
                }));
    }

    @Test
    void replayRestoredInflightBeforeDrainingOfflineMessagesWithoutDuplicates(Vertx vertx, VertxTestContext ctx) {
        AppConfig config = createConfig("local-node", false, false);
        LocalSessionManager sessionManager = new LocalSessionManager();
        LocalOfflineMessageStore offlineStore = new LocalOfflineMessageStore(10);
        SubscriptionManager subscriptionManager = SubscriptionManager.create(vertx);

        PublishHandler publishHandler = new PublishHandler(
                vertx, sessionManager, subscriptionManager, config,
                new LocalRetainMessageStore(), null, new NoOpAclProvider(), null, offlineStore);
        DisconnectHandler disconnectHandler = new DisconnectHandler(
                vertx, sessionManager, subscriptionManager, publishHandler);
        ConnectHandler connectHandler = new ConnectHandler(
                vertx, sessionManager, subscriptionManager, config, new NoOpAuthProvider(), offlineStore);

        ConcurrentHashMap<String, ClientSession> localSessions = new ConcurrentHashMap<>();
        FakeEndpoint ep1 = new FakeEndpoint("replay-order-client", false, null);
        FakeEndpoint ep2 = new FakeEndpoint("replay-order-client", false, null);

        connectHandler.handle(ep1.proxy, localSessions)
                .compose(s1 -> {
                    subscriptionManager.addSubscription("replay-order-client", "orders/+", 1);
                    s1.addSubscription("orders/+", 1);
                    s1.getPendingQoS1().put(1, ClientSession.PendingMessage.builder()
                            .messageId(1)
                            .topic("orders/1")
                            .payload("inflight-1".getBytes(StandardCharsets.UTF_8))
                            .qos(1)
                            .retain(false)
                            .state(ClientSession.DeliveryState.WAIT_PUBACK)
                            .sequence(s1.nextSequence())
                            .build());
                    return disconnectHandler.handle(ep1.proxy, s1, false);
                })
                .compose(v -> publishHandler.publishInternal("pub", "orders/2", Buffer.buffer("offline-2"),
                        MqttQoS.AT_LEAST_ONCE, false))
                .compose(v -> connectHandler.handle(ep2.proxy, localSessions))
                .onComplete(ctx.succeeding(s2 -> {
                    vertx.setTimer(50, id -> {
                        ctx.verify(() -> {
                            assertTrue(ep2.lastSessionPresent.get());
                            assertEquals(2, ep2.received.size(),
                                    "Expected 1 replayed inflight message + 1 drained offline message without duplicates, got: "
                                            + ep2.received.stream().map(r -> r.payload).toList());
                            assertEquals("inflight-1", ep2.received.get(0).payload,
                                    "Restored inflight message must be replayed first");
                            assertEquals("offline-2", ep2.received.get(1).payload,
                                    "Offline message must be drained after replay without being replayed again");
                        });
                        ctx.completeNow();
                    });
                }));
    }
}
