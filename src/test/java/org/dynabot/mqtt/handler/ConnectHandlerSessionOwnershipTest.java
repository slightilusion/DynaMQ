package org.dynabot.mqtt.handler;

import io.netty.handler.codec.mqtt.MqttConnectReturnCode;
import io.netty.handler.codec.mqtt.MqttQoS;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import io.vertx.mqtt.MqttAuth;
import io.vertx.mqtt.MqttEndpoint;
import org.dynabot.TestConfigs;
import org.dynabot.acl.AclProvider;
import org.dynabot.acl.AclRule;
import org.dynabot.acl.NoOpAclProvider;
import org.dynabot.auth.AuthProvider;
import org.dynabot.auth.AuthResult;
import org.dynabot.auth.NoOpAuthProvider;
import org.dynabot.config.AppConfig;
import org.dynabot.mqtt.delivery.OutboundMessageDelivery;
import org.dynabot.session.ClientSession;
import org.dynabot.session.LocalOfflineMessageStore;
import org.dynabot.session.LocalSessionManager;
import org.dynabot.session.OfflineMessage;
import org.dynabot.session.OfflineMessageStore;
import org.dynabot.session.RedisSessionManager;
import org.dynabot.session.SessionManager;
import org.dynabot.subscription.SubscriptionManager;
import org.dynabot.testutil.InMemoryRedisAPI;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(VertxExtension.class)
class ConnectHandlerSessionOwnershipTest {

    private static class TestAuthProvider implements AuthProvider {
        @Override
        public Future<AuthResult> authenticate(String clientId, String username, String password) {
            if (username != null && !username.isBlank()) {
                return Future.succeededFuture(AuthResult.success(username));
            }
            if ("token-for-alice".equals(password)) {
                return Future.succeededFuture(AuthResult.success("alice-principal"));
            }
            return Future.succeededFuture(AuthResult.failed("Invalid credentials"));
        }

        @Override
        public Future<Boolean> authorize(String clientId, String action, String topic) {
            return Future.succeededFuture(true);
        }
    }

    private static class FakeEndpoint {
        final String clientId;
        final boolean cleanSession;
        final MqttAuth auth;
        final AtomicBoolean connected = new AtomicBoolean(true);
        final AtomicBoolean closed = new AtomicBoolean(false);
        final AtomicBoolean accepted = new AtomicBoolean(false);
        final AtomicBoolean sessionPresent = new AtomicBoolean(false);
        final AtomicReference<MqttConnectReturnCode> rejectedCode = new AtomicReference<>();
        final List<String> receivedTopics = new CopyOnWriteArrayList<>();
        final List<String> receivedPayloads = new CopyOnWriteArrayList<>();
        final MqttEndpoint proxy;

        FakeEndpoint(String clientId, boolean cleanSession, String username, String password) {
            this(clientId, cleanSession, new MqttAuth(username, password));
        }

        FakeEndpoint(String clientId, boolean cleanSession, MqttAuth auth) {
            this.clientId = clientId;
            this.cleanSession = cleanSession;
            this.auth = auth;
            this.proxy = (MqttEndpoint) Proxy.newProxyInstance(
                    MqttEndpoint.class.getClassLoader(),
                    new Class<?>[]{MqttEndpoint.class},
                    (p, method, args) -> switch (method.getName()) {
                        case "clientIdentifier" -> clientId;
                        case "isCleanSession" -> cleanSession;
                        case "auth" -> auth;
                        case "will" -> null;
                        case "keepAliveTimeSeconds" -> 60;
                        case "isConnected" -> connected.get();
                        case "accept" -> {
                            accepted.set(true);
                            if (args != null && args.length == 1 && args[0] instanceof Boolean b) {
                                sessionPresent.set(b);
                            }
                            yield p;
                        }
                        case "reject" -> {
                            rejectedCode.set((MqttConnectReturnCode) args[0]);
                            yield p;
                        }
                        case "close" -> {
                            connected.set(false);
                            closed.set(true);
                            yield null;
                        }
                        case "publish" -> {
                            receivedTopics.add((String) args[0]);
                            receivedPayloads.add(((Buffer) args[1]).toString(StandardCharsets.UTF_8));
                            yield Future.succeededFuture(1);
                        }
                        default -> null;
                    });
        }
    }

    private AppConfig authConfig(String nodeName, boolean authEnabled, boolean redisEnabled) {
        return new AppConfig(TestConfigs.withTestSecurity(new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("cluster", new JsonObject().put("node-name", nodeName))
                        .put("auth", new JsonObject().put("enabled", authEnabled))
                        .put("redis", new JsonObject().put("enabled", redisEnabled))
                        .put("mqtt", new JsonObject().put("keep-alive-max", 300)))));
    }

    @Test
    void rejectsActiveSessionTakeoverAndKeepsVictimConnected(Vertx vertx, VertxTestContext ctx) {
        AppConfig config = authConfig("node-1", true, false);
        LocalSessionManager sessionManager = new LocalSessionManager();
        SubscriptionManager subscriptionManager = SubscriptionManager.create(vertx);
        ConnectHandler handler = new ConnectHandler(
                vertx, sessionManager, subscriptionManager, config, new TestAuthProvider());
        ConcurrentHashMap<String, ClientSession> localSessions = new ConcurrentHashMap<>();

        FakeEndpoint aliceEp = new FakeEndpoint("shared-device", false, "alice", "pw");
        FakeEndpoint bobEp = new FakeEndpoint("shared-device", true, "bob", "pw");

        handler.handle(aliceEp.proxy, localSessions)
                .compose(aliceSession -> handler.handle(bobEp.proxy, localSessions)
                        .transform(ar -> {
                            ctx.verify(() -> {
                                assertTrue(ar.failed(), "Bob's takeover attempt must fail");
                                assertEquals(MqttConnectReturnCode.CONNECTION_REFUSED_NOT_AUTHORIZED,
                                        bobEp.rejectedCode.get());
                                assertFalse(bobEp.accepted.get());
                                // Victim Alice stays connected and untouched
                                assertTrue(aliceEp.connected.get(), "Alice must remain connected");
                                assertFalse(aliceEp.closed.get(), "Alice's socket must not be closed");
                                assertSame(aliceSession, localSessions.get("shared-device"));
                            });
                            return Future.succeededFuture();
                        }))
                .onComplete(ctx.succeedingThenComplete());
    }

    @Test
    void rejectsOfflinePersistentTakeoverAndDeliversNoStateToAttacker(Vertx vertx, VertxTestContext ctx) {
        AppConfig config = authConfig("node-1", true, false);
        LocalSessionManager sessionManager = new LocalSessionManager();
        SubscriptionManager subscriptionManager = SubscriptionManager.create(vertx);
        OutboundMessageDelivery delivery = new OutboundMessageDelivery(sessionManager, config);
        OfflineMessageStore offlineStore = new LocalOfflineMessageStore(100);
        ConnectHandler handler = new ConnectHandler(
                vertx, sessionManager, subscriptionManager, config,
                new TestAuthProvider(), new NoOpAclProvider(), delivery, offlineStore);
        ConcurrentHashMap<String, ClientSession> localSessions = new ConcurrentHashMap<>();

        FakeEndpoint aliceEp = new FakeEndpoint("offline-device", false, "alice", "pw");
        FakeEndpoint bobEp = new FakeEndpoint("offline-device", false, "bob", "pw");

        handler.handle(aliceEp.proxy, localSessions)
                .compose(aliceSession -> {
                    aliceSession.addSubscription("alice/private", 1);
                    subscriptionManager.addSubscription("offline-device", "alice/private", 1);
                    // Queue an offline message while Alice disconnects
                    aliceEp.connected.set(false);
                    return sessionManager.disconnectSession(aliceSession)
                            .compose(v -> offlineStore.enqueue("offline-device",
                                    OfflineMessage.builder()
                                            .topic("alice/private")
                                            .payload("secret-payload".getBytes(StandardCharsets.UTF_8))
                                            .qos(1)
                                            .retain(false)
                                            .timestamp(System.currentTimeMillis())
                                            .build()));
                })
                .compose(v -> handler.handle(bobEp.proxy, localSessions)
                        .transform(ar -> {
                            ctx.verify(() -> {
                                assertTrue(ar.failed());
                                assertEquals(MqttConnectReturnCode.CONNECTION_REFUSED_NOT_AUTHORIZED,
                                        bobEp.rejectedCode.get());
                                assertFalse(bobEp.accepted.get());
                                assertTrue(bobEp.receivedPayloads.isEmpty(),
                                        "Bob must not receive Alice's offline or inflight messages");
                            });
                            return Future.succeededFuture();
                        }))
                .compose(v -> offlineStore.drain("offline-device"))
                .onComplete(ctx.succeeding(remaining -> {
                    ctx.verify(() -> {
                        assertEquals(1, remaining.size(), "Alice's offline queue must remain intact");
                        assertEquals("secret-payload", remaining.get(0).getPayloadAsBuffer().toString(StandardCharsets.UTF_8));
                    });
                    ctx.completeNow();
                }));
    }

    @Test
    void rejectsOfflineCleanSessionWipeAndPreservesOwnerState(Vertx vertx, VertxTestContext ctx) {
        AppConfig config = authConfig("node-1", true, false);
        LocalSessionManager sessionManager = new LocalSessionManager();
        SubscriptionManager subscriptionManager = SubscriptionManager.create(vertx);
        OutboundMessageDelivery delivery = new OutboundMessageDelivery(sessionManager, config);
        OfflineMessageStore offlineStore = new LocalOfflineMessageStore(100);
        ConnectHandler handler = new ConnectHandler(
                vertx, sessionManager, subscriptionManager, config,
                new TestAuthProvider(), new NoOpAclProvider(), delivery, offlineStore);
        ConcurrentHashMap<String, ClientSession> localSessions = new ConcurrentHashMap<>();

        FakeEndpoint aliceEp1 = new FakeEndpoint("wipe-target", false, "alice", "pw");
        FakeEndpoint bobCleanEp = new FakeEndpoint("wipe-target", true, "bob", "pw");
        FakeEndpoint aliceEp2 = new FakeEndpoint("wipe-target", false, "alice", "pw");

        handler.handle(aliceEp1.proxy, localSessions)
                .compose(aliceSession -> {
                    aliceSession.addSubscription("alice/alerts", 1);
                    aliceEp1.connected.set(false);
                    return sessionManager.disconnectSession(aliceSession)
                            .compose(v -> offlineStore.enqueue("wipe-target",
                                    OfflineMessage.builder()
                                            .topic("alice/alerts")
                                            .payload("important-alert".getBytes(StandardCharsets.UTF_8))
                                            .qos(1)
                                            .retain(false)
                                            .timestamp(System.currentTimeMillis())
                                            .build()));
                })
                .compose(v -> handler.handle(bobCleanEp.proxy, localSessions)
                        .transform(ar -> {
                            ctx.verify(() -> {
                                assertTrue(ar.failed());
                                assertEquals(MqttConnectReturnCode.CONNECTION_REFUSED_NOT_AUTHORIZED,
                                        bobCleanEp.rejectedCode.get());
                                assertFalse(bobCleanEp.accepted.get());
                            });
                            return Future.succeededFuture();
                        }))
                .compose(v -> handler.handle(aliceEp2.proxy, localSessions))
                .onComplete(ctx.succeeding(restored -> {
                    vertx.runOnContext(tick -> {
                        ctx.verify(() -> {
                            assertTrue(aliceEp2.accepted.get());
                            assertTrue(aliceEp2.sessionPresent.get());
                            assertEquals(1, restored.getSubscriptions().get("alice/alerts"));
                            assertEquals(List.of("important-alert"), aliceEp2.receivedPayloads);
                        });
                        ctx.completeNow();
                    });
                }));
    }

    @Test
    void allowsLegitimateOwnerReconnectForBothPersistentAndCleanSessions(Vertx vertx, VertxTestContext ctx) {
        AppConfig config = authConfig("node-1", true, false);
        LocalSessionManager sessionManager = new LocalSessionManager();
        SubscriptionManager subscriptionManager = SubscriptionManager.create(vertx);
        ConnectHandler handler = new ConnectHandler(
                vertx, sessionManager, subscriptionManager, config, new TestAuthProvider());
        ConcurrentHashMap<String, ClientSession> localSessions = new ConcurrentHashMap<>();

        FakeEndpoint aliceEp1 = new FakeEndpoint("alice-dev", false, "alice", "pw");
        FakeEndpoint aliceEp2 = new FakeEndpoint("alice-dev", false, "alice", "pw");
        FakeEndpoint aliceEp3 = new FakeEndpoint("alice-dev", true, "alice", "pw");

        handler.handle(aliceEp1.proxy, localSessions)
                .compose(s1 -> {
                    s1.addSubscription("alice/data", 1);
                    return handler.handle(aliceEp2.proxy, localSessions);
                })
                .compose(s2 -> {
                    ctx.verify(() -> {
                        assertTrue(aliceEp1.closed.get(), "Owner's older socket must be disconnected");
                        assertTrue(aliceEp2.accepted.get());
                        assertTrue(aliceEp2.sessionPresent.get());
                        assertEquals("alice", s2.getUsername());
                        assertEquals(1, s2.getSubscriptions().get("alice/data"));
                    });
                    return handler.handle(aliceEp3.proxy, localSessions);
                })
                .onComplete(ctx.succeeding(s3 -> {
                    ctx.verify(() -> {
                        assertTrue(aliceEp2.closed.get(), "Owner's second socket must be disconnected");
                        assertTrue(aliceEp3.accepted.get());
                        assertFalse(aliceEp3.sessionPresent.get());
                        assertEquals("alice", s3.getUsername());
                        assertTrue(s3.getSubscriptions().isEmpty());
                    });
                    ctx.completeNow();
                }));
    }

    @Test
    void revalidatesRestoredSubscriptionsAgainstAclOnReconnect(Vertx vertx, VertxTestContext ctx) {
        AppConfig config = authConfig("node-1", true, false);
        LocalSessionManager sessionManager = new LocalSessionManager();
        SubscriptionManager subscriptionManager = SubscriptionManager.create(vertx);
        Set<String> allowedTopics = ConcurrentHashMap.newKeySet();
        allowedTopics.add("sensors/allowed");
        allowedTopics.add("sensors/revoked");

        AclProvider dynamicAcl = new AclProvider() {
            @Override
            public Future<Boolean> checkPermission(String clientId, String username, String action, String topic) {
                if (ACTION_CONNECT.equals(action)) {
                    return Future.succeededFuture(true);
                }
                if (ACTION_SUBSCRIBE.equals(action)) {
                    return Future.succeededFuture(allowedTopics.contains(topic));
                }
                return Future.succeededFuture(true);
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
        };

        ConnectHandler handler = new ConnectHandler(
                vertx, sessionManager, subscriptionManager, config, new TestAuthProvider(), dynamicAcl);
        ConcurrentHashMap<String, ClientSession> localSessions = new ConcurrentHashMap<>();

        FakeEndpoint ep1 = new FakeEndpoint("acl-dev", false, "alice", "pw");
        FakeEndpoint ep2 = new FakeEndpoint("acl-dev", false, "alice", "pw");

        handler.handle(ep1.proxy, localSessions)
                .compose(s1 -> {
                    s1.addSubscription("sensors/allowed", 1);
                    s1.addSubscription("sensors/revoked", 1);
                    subscriptionManager.addSubscription("acl-dev", "sensors/allowed", 1);
                    subscriptionManager.addSubscription("acl-dev", "sensors/revoked", 1);
                    ep1.connected.set(false);
                    return sessionManager.disconnectSession(s1);
                })
                .compose(v -> {
                    // Revoke subscribe permission before reconnect
                    allowedTopics.remove("sensors/revoked");
                    return handler.handle(ep2.proxy, localSessions);
                })
                .onComplete(ctx.succeeding(restored -> {
                    ctx.verify(() -> {
                        assertTrue(ep2.accepted.get());
                        assertTrue(restored.getSubscriptions().containsKey("sensors/allowed"));
                        assertFalse(restored.getSubscriptions().containsKey("sensors/revoked"),
                                "Revoked topic must be dropped from restored session");
                        assertFalse(subscriptionManager.findMatchingSubscribers("sensors/allowed").isEmpty(),
                                "Allowed topic must be re-registered in SubscriptionManager");
                        assertTrue(subscriptionManager.findMatchingSubscribers("sensors/revoked").isEmpty(),
                                "Revoked topic must not remain in SubscriptionManager");
                    });
                    ctx.completeNow();
                }));
    }

    @Test
    void preservesEffectivePrincipalWhenEndpointAuthUsernameIsNull(Vertx vertx, VertxTestContext ctx) {
        AppConfig config = authConfig("node-1", true, false);
        LocalSessionManager sessionManager = new LocalSessionManager();
        SubscriptionManager subscriptionManager = SubscriptionManager.create(vertx);
        ConnectHandler handler = new ConnectHandler(
                vertx, sessionManager, subscriptionManager, config, new TestAuthProvider());
        ConcurrentHashMap<String, ClientSession> localSessions = new ConcurrentHashMap<>();

        // endpoint.auth() is non-null, username is null, password carries token -> principal "alice-principal"
        FakeEndpoint tokenEp = new FakeEndpoint("token-dev", false, null, "token-for-alice");

        handler.handle(tokenEp.proxy, localSessions)
                .onComplete(ctx.succeeding(session -> {
                    ctx.verify(() -> {
                        assertTrue(tokenEp.accepted.get());
                        assertEquals("alice-principal", session.getUsername(),
                                "Effective principal must not be overwritten with null endpoint.auth().getUsername()");
                    });
                    ctx.completeNow();
                }));
    }

    @Test
    void enforcesOwnershipAcrossNodesWithRedisSessionManager(Vertx vertx, VertxTestContext ctx) {
        InMemoryRedisAPI redis = new InMemoryRedisAPI();
        AppConfig node1Config = authConfig("node-1", true, true);
        AppConfig node2Config = authConfig("node-2", true, true);
        SessionManager node1Sessions = new RedisSessionManager(vertx, node1Config, redis.api());
        SessionManager node2Sessions = new RedisSessionManager(vertx, node2Config, redis.api());

        ConnectHandler node1Handler = new ConnectHandler(
                vertx, node1Sessions, SubscriptionManager.create(vertx), node1Config, new TestAuthProvider());
        ConnectHandler node2Handler = new ConnectHandler(
                vertx, node2Sessions, SubscriptionManager.create(vertx), node2Config, new TestAuthProvider());

        FakeEndpoint aliceOnNode1 = new FakeEndpoint("cluster-dev", false, "alice", "pw");
        FakeEndpoint bobOnNode2 = new FakeEndpoint("cluster-dev", true, "bob", "pw");

        node1Handler.handle(aliceOnNode1.proxy, new ConcurrentHashMap<>())
                .compose(aliceSession -> node2Handler.handle(bobOnNode2.proxy, new ConcurrentHashMap<>())
                        .transform(ar -> {
                            ctx.verify(() -> {
                                assertTrue(ar.failed());
                                assertEquals(MqttConnectReturnCode.CONNECTION_REFUSED_NOT_AUTHORIZED,
                                        bobOnNode2.rejectedCode.get());
                                assertTrue(redis.getPublishedMessages("dynamq:cluster:kick").isEmpty(),
                                        "No cluster kick must be published for unauthorized takeover");
                                assertNotNull(redis.getRaw(RedisSessionManager.SESSION_KEY_PREFIX + "cluster-dev"));
                            });
                            return Future.succeededFuture();
                        }))
                .onComplete(ctx.succeedingThenComplete());
    }

    @Test
    void unauthenticatedModeRemainsCompatibleWhenAuthDisabled(Vertx vertx, VertxTestContext ctx) {
        AppConfig config = authConfig("node-1", false, false);
        LocalSessionManager sessionManager = new LocalSessionManager();
        SubscriptionManager subscriptionManager = SubscriptionManager.create(vertx);
        ConnectHandler handler = new ConnectHandler(
                vertx, sessionManager, subscriptionManager, config, new NoOpAuthProvider());
        ConcurrentHashMap<String, ClientSession> localSessions = new ConcurrentHashMap<>();

        FakeEndpoint ep1 = new FakeEndpoint("dev-noauth", false, (MqttAuth) null);
        FakeEndpoint ep2 = new FakeEndpoint("dev-noauth", false, "any-user", null);

        handler.handle(ep1.proxy, localSessions)
                .compose(s1 -> handler.handle(ep2.proxy, localSessions))
                .onComplete(ctx.succeeding(s2 -> {
                    ctx.verify(() -> {
                        assertTrue(ep1.closed.get());
                        assertTrue(ep2.accepted.get());
                    });
                    ctx.completeNow();
                }));
    }
}
