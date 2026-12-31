package org.dynabot.subscription;

import io.netty.handler.codec.mqtt.MqttQoS;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import io.vertx.mqtt.MqttEndpoint;
import io.vertx.redis.client.RedisConnection;
import io.vertx.redis.client.Response;
import io.vertx.redis.client.impl.types.BulkType;
import io.vertx.redis.client.impl.types.MultiType;
import io.vertx.redis.client.impl.types.SimpleStringType;
import org.dynabot.TestConfigs;
import org.dynabot.acl.NoOpAclProvider;
import org.dynabot.auth.NoOpAuthProvider;
import org.dynabot.config.AppConfig;
import org.dynabot.mqtt.handler.ConnectHandler;
import org.dynabot.mqtt.handler.DisconnectHandler;
import org.dynabot.mqtt.handler.PublishHandler;
import org.dynabot.retain.LocalRetainMessageStore;
import org.dynabot.session.ClientSession;
import org.dynabot.session.RedisOfflineMessageStore;
import org.dynabot.session.RedisSessionManager;
import org.dynabot.session.TestSessionFactory;
import org.dynabot.testutil.InMemoryRedisAPI;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(VertxExtension.class)
class OfflineSubscriptionTrieSyncTest {

    private AppConfig createConfig(String nodeName) {
        return new AppConfig(TestConfigs.withTestSecurity(new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("cluster", new JsonObject()
                                .put("enabled", false)
                                .put("node-name", nodeName))
                        .put("mqtt", new JsonObject()
                                .put("keep-alive-max", 300)
                                .put("session-expiry", 3600)
                                .put("offline-queue-max-size", 100))
                        .put("redis", new JsonObject().put("enabled", true))
                        .put("kafka", new JsonObject().put("enabled", false)))));
    }

    private static class FakeEndpoint {
        final String clientId;
        final boolean cleanSession;
        final AtomicBoolean connected = new AtomicBoolean(true);
        final List<String> receivedPayloads = new CopyOnWriteArrayList<>();
        final MqttEndpoint proxy;

        FakeEndpoint(String clientId, boolean cleanSession) {
            this.clientId = clientId;
            this.cleanSession = cleanSession;
            this.proxy = (MqttEndpoint) Proxy.newProxyInstance(
                    MqttEndpoint.class.getClassLoader(),
                    new Class<?>[]{MqttEndpoint.class},
                    (p, method, args) -> switch (method.getName()) {
                        case "clientIdentifier" -> clientId;
                        case "isCleanSession" -> cleanSession;
                        case "auth", "will" -> null;
                        case "keepAliveTimeSeconds" -> 60;
                        case "isConnected" -> connected.get();
                        case "accept" -> p;
                        case "close" -> {
                            connected.set(false);
                            yield null;
                        }
                        case "publish" -> {
                            Buffer payload = (Buffer) args[1];
                            receivedPayloads.add(payload.toString(StandardCharsets.UTF_8));
                            yield Future.succeededFuture(1);
                        }
                        case "toString" -> "FakeEndpoint(" + clientId + ")";
                        default -> null;
                    });
        }
    }

    @Test
    void publishWithOnlyOnlineSubscribersIssuesZeroRedisCommandsAndZeroKeysCalls(Vertx vertx, VertxTestContext ctx) {
        InMemoryRedisAPI redis = new InMemoryRedisAPI();
        AppConfig config = createConfig("node-a");
        RedisSessionManager sessions = TestSessionFactory.createRedisSessionManager(vertx, config, redis.api());
        RedisOfflineMessageStore offlineStore = TestSessionFactory.createRedisOfflineMessageStore(config, redis.api());
        SubscriptionManager subs = SubscriptionManager.create(vertx, config);
        subs.setRedis(redis.api());

        PublishHandler publishHandler = new PublishHandler(
                vertx, sessions, subs, config,
                new LocalRetainMessageStore(), null, new NoOpAclProvider(), null, offlineStore);
        ConnectHandler connectHandler = new ConnectHandler(
                vertx, sessions, subs, config, new NoOpAuthProvider(), offlineStore);

        ConcurrentHashMap<String, ClientSession> localSessions = new ConcurrentHashMap<>();
        FakeEndpoint onlineEp = new FakeEndpoint("online-client", false);

        connectHandler.handle(onlineEp.proxy, localSessions)
                .compose(session -> {
                    subs.addSubscription("online-client", "sensors/+/temp", 2);
                    session.addSubscription("sensors/+/temp", 2);
                    return sessions.updateSession(session);
                })
                .compose(v -> {
                    // Reset counters after setup so we measure ONLY the publish hot path
                    redis.resetCommandCounts();
                    // Publish to a topic with no matching offline subscribers and no persistent inflight delivery
                    return publishHandler.publishInternal("pub-1", "other/unmatched/topic",
                                    Buffer.buffer("no-offline-match"), MqttQoS.EXACTLY_ONCE, false)
                            .compose(x -> {
                                ctx.verify(() -> assertEquals(0, redis.getTotalCommandCount(),
                                        "Zero Redis round-trips must occur when no offline subscribers match"));
                                return publishHandler.publishInternal("pub-1", "sensors/room1/temp",
                                                Buffer.buffer("22.5"), MqttQoS.AT_LEAST_ONCE, false)
                                        .compose(y -> publishHandler.publishInternal("pub-1", "sensors/room2/temp",
                                                Buffer.buffer("23.0"), MqttQoS.EXACTLY_ONCE, false));
                            });
                })
                .onComplete(ctx.succeeding(v -> {
                    vertx.setTimer(50, id -> {
                        ctx.verify(() -> {
                            assertEquals(0, redis.getCommandCount("keys"),
                                    "Zero KEYS commands must execute during QoS 1/2 publish");
                            assertEquals(0, redis.getCommandCount("mget"),
                                    "Zero MGET commands must execute during QoS 1/2 publish");
                            assertEquals(0, redis.getCommandCount("exists"),
                                    "Zero EXISTS commands must execute when no offline subscribers match");
                            assertEquals(0, redis.getCommandCount("get"),
                                    "Zero GET commands must execute for offline subscriber lookup");
                            assertEquals(0, redis.getCommandCount("sscan"),
                                    "Zero SSCAN commands must execute during QoS 1/2 publish");
                            assertEquals(2, onlineEp.receivedPayloads.size(),
                                    "Online subscriber should still receive both live messages");
                        });
                        ctx.completeNow();
                    });
                }));
    }

    @Test
    void multiNodePubSubSyncPropagatesDisconnectEnqueueAndReconnectAcrossNodes(Vertx vertx, VertxTestContext ctx) {
        InMemoryRedisAPI redis = new InMemoryRedisAPI();
        AppConfig configA = createConfig("node-a");
        AppConfig configB = createConfig("node-b");
        AppConfig configC = createConfig("node-c");

        // Node A: client connects, subscribes, and disconnects
        RedisSessionManager sessionsA = TestSessionFactory.createRedisSessionManager(vertx, configA, redis.api());
        RedisOfflineMessageStore offlineA = TestSessionFactory.createRedisOfflineMessageStore(configA, redis.api());
        SubscriptionManager subsA = SubscriptionManager.create(vertx, configA);
        subsA.setRedis(redis.api());
        ConnectHandler connectA = new ConnectHandler(vertx, sessionsA, subsA, configA, new NoOpAuthProvider(), offlineA);
        DisconnectHandler disconnectA = new DisconnectHandler(vertx, sessionsA, subsA);

        // Node B: publishes QoS 1 and QoS 2 messages while client is offline
        RedisSessionManager sessionsB = TestSessionFactory.createRedisSessionManager(vertx, configB, redis.api());
        RedisOfflineMessageStore offlineB = TestSessionFactory.createRedisOfflineMessageStore(configB, redis.api());
        SubscriptionManager subsB = SubscriptionManager.create(vertx, configB);
        subsB.setRedis(redis.api());
        PublishHandler publishB = new PublishHandler(
                vertx, sessionsB, subsB, configB,
                new LocalRetainMessageStore(), null, new NoOpAclProvider(), null, offlineB);

        // Node C: client reconnects and drains queued messages
        RedisSessionManager sessionsC = TestSessionFactory.createRedisSessionManager(vertx, configC, redis.api());
        RedisOfflineMessageStore offlineC = TestSessionFactory.createRedisOfflineMessageStore(configC, redis.api());
        SubscriptionManager subsC = SubscriptionManager.create(vertx, configC);
        subsC.setRedis(redis.api());
        ConnectHandler connectC = new ConnectHandler(vertx, sessionsC, subsC, configC, new NoOpAuthProvider(), offlineC);

        // Wire Redis Pub/Sub fan-out between Node A, Node B, and Node C
        redis.addPubSubListener(SubscriptionManager.OFFLINE_SYNC_CHANNEL, subsA::handleOfflineSyncMessage);
        redis.addPubSubListener(SubscriptionManager.OFFLINE_SYNC_CHANNEL, subsB::handleOfflineSyncMessage);
        redis.addPubSubListener(SubscriptionManager.OFFLINE_SYNC_CHANNEL, subsC::handleOfflineSyncMessage);

        ConcurrentHashMap<String, ClientSession> localA = new ConcurrentHashMap<>();
        ConcurrentHashMap<String, ClientSession> localC = new ConcurrentHashMap<>();
        FakeEndpoint epA = new FakeEndpoint("roaming-client", false);
        FakeEndpoint epC = new FakeEndpoint("roaming-client", false);

        connectA.handle(epA.proxy, localA)
                .compose(session -> {
                    subsA.addSubscription("roaming-client", "telemetry/+/metrics", 2);
                    subsA.addSubscription("roaming-client", "$share/workers/telemetry/+/metrics", 1);
                    session.addSubscription("telemetry/+/metrics", 2);
                    session.addSubscription("$share/workers/telemetry/+/metrics", 1);
                    return sessionsA.updateSession(session).map(session);
                })
                .compose(session -> disconnectA.handle(epA.proxy, session, false))
                .compose(v -> {
                    ctx.verify(() -> {
                        assertTrue(redis.getSetMembers(SubscriptionManager.OFFLINE_CLIENTS_KEY).contains("roaming-client"),
                                "Disconnected persistent client must be registered in Redis offline index");
                        // Node B and Node C must see the client in their local offline tries via Pub/Sub
                        Map<String, Integer> matchesB = subsB.findPersistedMatchingSubscribers("telemetry/dev1/metrics").result();
                        assertEquals(2, matchesB.get("roaming-client"),
                                "Node B offline trie must contain disconnected client's non-shared filter");
                    });

                    redis.resetCommandCounts();
                    return publishB.publishInternal("pub-b", "telemetry/dev1/metrics",
                                    Buffer.buffer("qos1-payload"), MqttQoS.AT_LEAST_ONCE, false)
                            .compose(x -> publishB.publishInternal("pub-b", "telemetry/dev2/metrics",
                                    Buffer.buffer("qos2-payload"), MqttQoS.EXACTLY_ONCE, false));
                })
                .compose(v -> {
                    ctx.verify(() -> assertEquals(0, redis.getCommandCount("keys"),
                            "Node B publish must never invoke Redis KEYS"));
                    return connectC.handle(epC.proxy, localC);
                })
                .onComplete(ctx.succeeding(restored -> {
                    vertx.setTimer(50, id -> {
                        ctx.verify(() -> {
                            assertFalse(redis.getSetMembers(SubscriptionManager.OFFLINE_CLIENTS_KEY).contains("roaming-client"),
                                    "Reconnect on Node C must remove client from Redis offline index");
                            assertTrue(subsA.findPersistedMatchingSubscribers("telemetry/dev1/metrics").result().isEmpty(),
                                    "Node A offline trie must evict reconnected client via Pub/Sub");
                            assertTrue(subsB.findPersistedMatchingSubscribers("telemetry/dev1/metrics").result().isEmpty(),
                                    "Node B offline trie must evict reconnected client via Pub/Sub");
                            assertTrue(subsC.findPersistedMatchingSubscribers("telemetry/dev1/metrics").result().isEmpty(),
                                    "Node C offline trie must evict reconnected client locally");
                            assertEquals(List.of("qos1-payload", "qos2-payload"), epC.receivedPayloads,
                                    "Node C must drain all QoS 1 and QoS 2 messages enqueued by Node B");
                        });
                        ctx.completeNow();
                    });
                }));
    }

    @Test
    void cleanSessionConnectAndRedisSessionDeleteEvictOfflineClientAcrossNodes(Vertx vertx, VertxTestContext ctx) {
        InMemoryRedisAPI redis = new InMemoryRedisAPI();
        AppConfig configA = createConfig("node-a");
        AppConfig configB = createConfig("node-b");

        RedisSessionManager sessionsA = TestSessionFactory.createRedisSessionManager(vertx, configA, redis.api());
        SubscriptionManager subsA = SubscriptionManager.create(vertx, configA);
        subsA.setRedis(redis.api());
        SubscriptionManager subsB = SubscriptionManager.create(vertx, configB);
        subsB.setRedis(redis.api());

        redis.addPubSubListener(SubscriptionManager.OFFLINE_SYNC_CHANNEL, subsA::handleOfflineSyncMessage);
        redis.addPubSubListener(SubscriptionManager.OFFLINE_SYNC_CHANNEL, subsB::handleOfflineSyncMessage);

        // Client 1 disconnects persistently, then reconnects with cleanSession=true
        subsA.addSubscription("clean-reconnect", "alerts/#", 1);
        subsA.removeLocalSubscriptions("clean-reconnect");
        assertEquals(1, subsB.findPersistedMatchingSubscribers("alerts/1").result().get("clean-reconnect"));

        ConnectHandler connectB = new ConnectHandler(
                vertx, sessionsA, subsB, configB, new NoOpAuthProvider(), (org.dynabot.session.OfflineMessageStore) null);
        FakeEndpoint cleanEp = new FakeEndpoint("clean-reconnect", true);

        // Client 2 disconnects persistently, then is permanently deleted via RedisSessionManager
        subsA.addSubscription("deleted-by-sm", "events/#", 2);
        subsA.removeLocalSubscriptions("deleted-by-sm");
        assertEquals(2, subsB.findPersistedMatchingSubscribers("events/x").result().get("deleted-by-sm"));

        connectB.handle(cleanEp.proxy, new ConcurrentHashMap<>())
                .compose(v -> sessionsA.removeSession("deleted-by-sm", true))
                .onComplete(ctx.succeeding(v -> {
                    ctx.verify(() -> {
                        assertTrue(subsA.findPersistedMatchingSubscribers("alerts/1").result().isEmpty(),
                                "Clean-session connect must evict client from Node A offline trie");
                        assertTrue(subsB.findPersistedMatchingSubscribers("alerts/1").result().isEmpty(),
                                "Clean-session connect must evict client from Node B offline trie");
                        assertFalse(redis.getSetMembers(SubscriptionManager.OFFLINE_CLIENTS_KEY).contains("clean-reconnect"));

                        assertTrue(subsA.findPersistedMatchingSubscribers("events/x").result().isEmpty(),
                                "RedisSessionManager permanent delete must evict client from Node A offline trie");
                        assertTrue(subsB.findPersistedMatchingSubscribers("events/x").result().isEmpty(),
                                "RedisSessionManager permanent delete must evict client from Node B offline trie");
                        assertFalse(redis.getSetMembers(SubscriptionManager.OFFLINE_CLIENTS_KEY).contains("deleted-by-sm"));
                    });
                    ctx.completeNow();
                }));
    }

    @Test
    void takeoverDisconnectDoesNotAddClientToOfflineTrie(Vertx vertx) {
        InMemoryRedisAPI redis = new InMemoryRedisAPI();
        AppConfig config = createConfig("node-a");
        SubscriptionManager subs = SubscriptionManager.create(vertx, config);
        subs.setRedis(redis.api());

        subs.addSubscription("takeover-client", "devices/1/#", 1);
        int removed = subs.removeLocalRoutingOnly("takeover-client");

        assertEquals(1, removed);
        assertTrue(subs.findMatchingSubscribers("devices/1/status").isEmpty(),
                "Active local routing entry should be removed");
        assertTrue(subs.findPersistedMatchingSubscribers("devices/1/status").result().isEmpty(),
                "Takeover disconnect must NOT add client to offline trie");
        assertFalse(redis.getSetMembers(SubscriptionManager.OFFLINE_CLIENTS_KEY).contains("takeover-client"),
                "Takeover disconnect must NOT add client to Redis offline index");
        assertTrue(redis.getPublishedMessages(SubscriptionManager.OFFLINE_SYNC_CHANNEL).isEmpty(),
                "Takeover disconnect must NOT publish offline add event");
    }

    @Test
    void startupAndReconnectHydrationUsesSscanAndMgetWithoutKeysAndPrunesStaleEntries(Vertx vertx, VertxTestContext ctx) {
        InMemoryRedisAPI redis = new InMemoryRedisAPI();
        redis.setSscanPageSize(2); // Force multi-page SSCAN iteration

        // Pre-populate Redis with 3 offline persistent clients + 1 stale index entry (no subscription key)
        // + 1 client with only a shared subscription
        redis.api().set(List.of("dynamq:subscriptions:c1", "{\"sensors/+/temp\":1,\"$share/g1/jobs/#\":2}"));
        redis.api().set(List.of("dynamq:subscriptions:c2", "{\"alerts/#\":2}"));
        redis.api().set(List.of("dynamq:subscriptions:c3", "{\"$share/g2/only-shared/#\":1}"));
        redis.api().sadd(List.of(SubscriptionManager.OFFLINE_CLIENTS_KEY, "c1", "c2", "c3", "stale-missing"));

        AppConfig config = createConfig("node-new");
        SubscriptionManager subs = SubscriptionManager.create(vertx, config);
        subs.setRedis(redis.api());

        // Simulate a stale entry in local offline trie from before a Redis disconnect
        subs.handleOfflineSyncMessage(new JsonObject()
                .put("action", "add")
                .put("clientId", "reconnected-while-down")
                .put("subscriptions", new JsonObject().put("old/topic", 1))
                .put("sourceNode", "node-other")
                .encode());
        assertEquals(1, subs.findPersistedMatchingSubscribers("old/topic").result().get("reconnected-while-down"));

        redis.resetCommandCounts();
        subs.hydrateOfflineSubscriptions()
                .onComplete(ctx.succeeding(v -> {
                    ctx.verify(() -> {
                        assertEquals(0, redis.getCommandCount("keys"),
                                "Hydration must NEVER call Redis KEYS");
                        assertTrue(redis.getCommandCount("sscan") >= 2,
                                "Hydration must use cursor-based SSCAN across pages");
                        assertTrue(redis.getCommandCount("mget") >= 1,
                                "Hydration must use batched MGET reads");

                        assertEquals(1, subs.findPersistedMatchingSubscribers("sensors/r1/temp").result().get("c1"));
                        assertTrue(subs.findPersistedMatchingSubscribers("jobs/1").result().isEmpty(),
                                "Shared subscriptions must be excluded during hydration");
                        assertEquals(2, subs.findPersistedMatchingSubscribers("alerts/high").result().get("c2"));
                        assertTrue(subs.findPersistedMatchingSubscribers("only-shared/1").result().isEmpty(),
                                "Shared-only clients must not appear in offline trie");
                        assertTrue(subs.findPersistedMatchingSubscribers("old/topic").result().isEmpty(),
                                "Clients removed from Redis while disconnected must be pruned on reconnect hydration");

                        // Stale index members (missing key or shared-only) should be self-healed via SREM
                        assertFalse(redis.getSetMembers(SubscriptionManager.OFFLINE_CLIENTS_KEY).contains("stale-missing"));
                        assertFalse(redis.getSetMembers(SubscriptionManager.OFFLINE_CLIENTS_KEY).contains("c3"));
                    });
                    ctx.completeNow();
                }));
    }

    @Test
    void pubSubConnectionDeliversSyncMessagesAndTriggersHydrationOnSubscribe(Vertx vertx, VertxTestContext ctx) {
        InMemoryRedisAPI redis = new InMemoryRedisAPI();
        redis.api().set(List.of("dynamq:subscriptions:preexisting", "{\"boot/#\":1}"));
        redis.api().sadd(List.of(SubscriptionManager.OFFLINE_CLIENTS_KEY, "preexisting"));

        AppConfig config = createConfig("node-sub");
        SubscriptionManager subs = SubscriptionManager.create(vertx, config);
        subs.setRedis(redis.api());

        AtomicReference<Handler<Response>> messageHandlerRef = new AtomicReference<>();
        RedisConnection fakeConn = (RedisConnection) Proxy.newProxyInstance(
                RedisConnection.class.getClassLoader(),
                new Class<?>[]{RedisConnection.class},
                (p, method, args) -> switch (method.getName()) {
                    case "handler" -> {
                        @SuppressWarnings("unchecked")
                        Handler<Response> h = (Handler<Response>) args[0];
                        messageHandlerRef.set(h);
                        yield p;
                    }
                    case "exceptionHandler", "endHandler" -> p;
                    case "send" -> Future.succeededFuture(SimpleStringType.OK);
                    case "close" -> Future.succeededFuture();
                    default -> null;
                });

        subs.attachOfflinePubSubConnection(fakeConn);

        vertx.setTimer(100, id -> {
            ctx.verify(() -> {
                assertEquals(1, subs.findPersistedMatchingSubscribers("boot/ready").result().get("preexisting"),
                        "Subscribing to Pub/Sub channel must trigger initial hydration");
                assertNotNull(messageHandlerRef.get(), "Pub/Sub message handler must be attached");

                // Deliver a live Pub/Sub 'add' frame from another node
                JsonObject addMsg = new JsonObject()
                        .put("action", "add")
                        .put("clientId", "remote-offline")
                        .put("subscriptions", new JsonObject().put("live/+/event", 2))
                        .put("sourceNode", "node-other");
                MultiType frame = MultiType.create(3, false);
                frame.add(BulkType.create(Buffer.buffer("message"), false));
                frame.add(BulkType.create(Buffer.buffer(SubscriptionManager.OFFLINE_SYNC_CHANNEL), false));
                frame.add(BulkType.create(Buffer.buffer(addMsg.encode()), false));
                messageHandlerRef.get().handle(frame);

                assertEquals(2, subs.findPersistedMatchingSubscribers("live/42/event").result().get("remote-offline"),
                        "Pub/Sub add frame must populate local offline trie");
                assertEquals(0, redis.getCommandCount("keys"));
            });
            subs.stop();
            ctx.completeNow();
        });
    }
}
