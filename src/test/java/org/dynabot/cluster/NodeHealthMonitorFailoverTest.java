package org.dynabot.cluster;

import io.netty.handler.codec.mqtt.MqttQoS;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import io.vertx.mqtt.MqttEndpoint;
import org.dynabot.TestConfigs;
import org.dynabot.acl.NoOpAclProvider;
import org.dynabot.auth.NoOpAuthProvider;
import org.dynabot.config.AppConfig;
import org.dynabot.metrics.MetricsVerticle;
import org.dynabot.mqtt.delivery.OutboundMessageDelivery;
import org.dynabot.mqtt.handler.ConnectHandler;
import org.dynabot.mqtt.handler.DisconnectHandler;
import org.dynabot.mqtt.handler.PublishHandler;
import org.dynabot.retain.LocalRetainMessageStore;
import org.dynabot.retain.RetainMessageStore;
import org.dynabot.session.ClientSession;
import org.dynabot.session.RedisSessionManager;
import org.dynabot.subscription.SubscriptionManager;
import org.dynabot.testutil.InMemoryRedisAPI;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(VertxExtension.class)
class NodeHealthMonitorFailoverTest {

    private AppConfig createConfig(String nodeName) {
        return new AppConfig(TestConfigs.withTestSecurity(new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("cluster", new JsonObject()
                                .put("enabled", true)
                                .put("node-name", nodeName))
                        .put("mqtt", new JsonObject()
                                .put("keep-alive-max", 60)
                                .put("session-expiry", 3600))
                        .put("redis", new JsonObject().put("enabled", true))
                        .put("kafka", new JsonObject().put("enabled", false)))));
    }

    private MqttEndpoint fakeEndpoint(String clientId, List<String> receivedTopics, List<String> receivedPayloads) {
        return (MqttEndpoint) Proxy.newProxyInstance(
                MqttEndpoint.class.getClassLoader(),
                new Class<?>[] { MqttEndpoint.class },
                (proxy, method, args) -> switch (method.getName()) {
                    case "clientIdentifier" -> clientId;
                    case "isConnected" -> true;
                    case "isCleanSession" -> false;
                    case "keepAliveTimeSeconds" -> 30;
                    case "accept" -> proxy;
                    case "publish" -> {
                        if (receivedTopics != null) {
                            receivedTopics.add((String) args[0]);
                        }
                        if (receivedPayloads != null && args[1] instanceof Buffer buf) {
                            receivedPayloads.add(buf.toString(StandardCharsets.UTF_8));
                        }
                        yield Future.succeededFuture(1);
                    }
                    default -> null;
                });
    }

    @Test
    void handleNodeFailureCleansFailedNodeConnectionsAndPreservesHealthyAndReconnectedClients(
            Vertx vertx, VertxTestContext ctx) throws Throwable {
        MetricsVerticle.resetInMemoryMetrics();
        InMemoryRedisAPI redis = new InMemoryRedisAPI();
        AppConfig node1Config = createConfig("node-1");
        AppConfig node2Config = createConfig("node-2");
        AppConfig node3Config = createConfig("node-3");

        RedisSessionManager node1Sessions = new RedisSessionManager(vertx, node1Config, redis.api());
        RedisSessionManager node2Sessions = new RedisSessionManager(vertx, node2Config, redis.api());
        RedisSessionManager node3Sessions = new RedisSessionManager(vertx, node3Config, redis.api());

        // Seed active nodes
        redis.api().sadd(List.of("dynamq:nodes:active", "node-1", "node-2", "node-3"));

        // client-dead-1 & client-dead-2 on failed node-1
        // client-healthy on healthy node-2
        // client-reconnected initially on node-1, then reconnected to node-3 before failover runs
        node1Sessions.createSession("client-dead-1", true)
                .compose(s -> node1Sessions.createSession("client-dead-2", false))
                .compose(s -> node2Sessions.createSession("client-healthy", false))
                .compose(s -> node1Sessions.createSession("client-reconnected", false))
                .compose(s -> node3Sessions.createSession("client-reconnected", false))
                .compose(reconnectedSession -> {
                    NodeHealthMonitor monitor = new NodeHealthMonitor(
                            vertx, node2Config, node2Sessions, redis.api(),
                            (cid, topic, payload, qos, retain) -> Future.succeededFuture());
                    return monitor.handleNodeFailure("node-1").map(result -> {
                        ctx.verify(() -> {
                            assertEquals("node-1", result.failedNodeId());
                            assertEquals(2, result.cleanedConnections(),
                                    "Exactly 2 failed-node connections should be cleaned");
                            assertEquals(0, result.publishedWills());
                            assertEquals(2L, MetricsVerticle.getFailoverConnectionsCleaned());

                            // Failed node connections removed
                            assertNull(redis.getRaw(RedisSessionManager.CONNECTION_KEY_PREFIX + "client-dead-1"));
                            assertNull(redis.getRaw(RedisSessionManager.CONNECTION_KEY_PREFIX + "client-dead-2"));
                            assertFalse(redis.getSetMembers(RedisSessionManager.ACTIVE_CONNECTIONS_KEY)
                                    .contains("client-dead-1"));
                            assertFalse(redis.getSetMembers(RedisSessionManager.ACTIVE_CONNECTIONS_KEY)
                                    .contains("client-dead-2"));

                            // Healthy node client preserved
                            assertNotNull(redis.getRaw(RedisSessionManager.CONNECTION_KEY_PREFIX + "client-healthy"));
                            assertTrue(redis.getRaw(RedisSessionManager.CONNECTION_KEY_PREFIX + "client-healthy")
                                    .startsWith("node-2:"));
                            assertTrue(redis.getSetMembers(RedisSessionManager.ACTIVE_CONNECTIONS_KEY)
                                    .contains("client-healthy"));

                            // Already-reconnected client on node-3 preserved intact
                            String reconnectedVal = redis.getRaw(
                                    RedisSessionManager.CONNECTION_KEY_PREFIX + "client-reconnected");
                            assertEquals("node-3:" + reconnectedSession.getConnectionId(), reconnectedVal);
                            assertTrue(redis.getSetMembers(RedisSessionManager.ACTIVE_CONNECTIONS_KEY)
                                    .contains("client-reconnected"));

                            // Failed node removed from active nodes set
                            assertFalse(redis.getSetMembers("dynamq:nodes:active").contains("node-1"));
                            assertTrue(redis.getSetMembers("dynamq:nodes:active").contains("node-2"));
                        });
                        return result;
                    });
                })
                .onComplete(ctx.succeeding(v -> ctx.completeNow()));

        assertTrue(ctx.awaitCompletion(5, TimeUnit.SECONDS));
    }

    @Test
    void handleNodeFailurePublishesFailoverLwtThroughPublishHandlerIncludingRetainedAndLocalSubscribers(
            Vertx vertx, VertxTestContext ctx) throws Throwable {
        MetricsVerticle.resetInMemoryMetrics();
        InMemoryRedisAPI redis = new InMemoryRedisAPI();
        AppConfig node1Config = createConfig("node-1");
        AppConfig node2Config = createConfig("node-2");

        RedisSessionManager node1Sessions = new RedisSessionManager(vertx, node1Config, redis.api());
        RedisSessionManager node2Sessions = new RedisSessionManager(vertx, node2Config, redis.api());
        SubscriptionManager node2Subs = SubscriptionManager.create(vertx, node2Config);
        RetainMessageStore retainStore = new LocalRetainMessageStore();
        OutboundMessageDelivery delivery = new OutboundMessageDelivery(node2Sessions, node2Config);
        PublishHandler publishHandler = new PublishHandler(
                node2Sessions, node2Subs, retainStore, null, new NoOpAclProvider(), delivery, null, null);

        // Local subscriber on surviving node-2 subscribed to "devices/+/status"
        List<String> receivedTopics = new CopyOnWriteArrayList<>();
        List<String> receivedPayloads = new CopyOnWriteArrayList<>();
        MqttEndpoint subEndpoint = fakeEndpoint("sub-on-node2", receivedTopics, receivedPayloads);

        node2Sessions.createSession("sub-on-node2", false)
                .compose(subSession -> {
                    subSession.setEndpoint(subEndpoint);
                    subSession.setContext(vertx.getOrCreateContext());
                    node2Subs.addSubscription("sub-on-node2", "devices/+/status", 1);
                    return node2Sessions.updateSession(subSession);
                })
                // Client with retained LWT connected on node-1
                .compose(v -> node1Sessions.createSession("sensor-1", false))
                .compose(sensorSession -> {
                    sensorSession.setWillMessage(ClientSession.WillMessage.builder()
                            .topic("devices/sensor-1/status")
                            .payload("offline".getBytes(StandardCharsets.UTF_8))
                            .qos(1)
                            .retain(true)
                            .build());
                    return node1Sessions.updateSession(sensorSession);
                })
                .compose(v -> {
                    ctx.verify(() -> assertNotNull(
                            redis.getRaw(RedisSessionManager.LWT_KEY_PREFIX + "sensor-1"),
                            "LWT metadata must be persisted in Redis on CONNECT/update"));

                    NodeHealthMonitor monitor = new NodeHealthMonitor(
                            vertx, node2Config, node2Sessions, redis.api(), publishHandler::publishInternal);
                    return monitor.handleNodeFailure("node-1");
                })
                .compose(result -> retainStore.get("devices/sensor-1/status").map(retained -> {
                    ctx.verify(() -> {
                        assertEquals(1, result.cleanedConnections());
                        assertEquals(1, result.publishedWills());
                        assertEquals(1L, MetricsVerticle.getFailoverLwtPublished());
                        assertNull(redis.getRaw(RedisSessionManager.CONNECTION_KEY_PREFIX + "sensor-1"));
                        assertNull(redis.getRaw(RedisSessionManager.LWT_KEY_PREFIX + "sensor-1"),
                                "Persisted LWT key must be deleted after failover claim");

                        // Retained LWT stored in RetainMessageStore
                        assertTrue(retained.isPresent(), "Retained LWT must be stored when willRetain=true");
                        assertEquals("offline", new String(retained.get().getPayload(), StandardCharsets.UTF_8));
                        assertEquals(1, retained.get().getQos());

                        // Persistent session must still exist for future reconnect
                        assertNotNull(redis.getRaw(RedisSessionManager.SESSION_KEY_PREFIX + "sensor-1"),
                                "Persistent session metadata must survive node failover");
                    });
                    return result;
                }))
                .onComplete(ctx.succeeding(v -> vertx.setTimer(100, id -> ctx.verify(() -> {
                    assertEquals(List.of("devices/sensor-1/status"), receivedTopics);
                    assertEquals(List.of("offline"), receivedPayloads);
                    ctx.completeNow();
                }))));

        assertTrue(ctx.awaitCompletion(5, TimeUnit.SECONDS));
    }

    @Test
    void concurrentFailoverDetectionAcrossSurvivingNodesPublishesLwtExactlyOnce(
            Vertx vertx, VertxTestContext ctx) throws Throwable {
        MetricsVerticle.resetInMemoryMetrics();
        InMemoryRedisAPI redis = new InMemoryRedisAPI();
        AppConfig node1Config = createConfig("node-1");
        AppConfig node2Config = createConfig("node-2");
        AppConfig node3Config = createConfig("node-3");

        RedisSessionManager node1Sessions = new RedisSessionManager(vertx, node1Config, redis.api());
        RedisSessionManager node2Sessions = new RedisSessionManager(vertx, node2Config, redis.api());
        RedisSessionManager node3Sessions = new RedisSessionManager(vertx, node3Config, redis.api());

        AtomicInteger publishCount = new AtomicInteger(0);
        NodeHealthMonitor.WillMessagePublisher countingPublisher = (cid, topic, payload, qos, retain) -> {
            publishCount.incrementAndGet();
            return Future.succeededFuture();
        };

        NodeHealthMonitor monitor2 = new NodeHealthMonitor(
                vertx, node2Config, node2Sessions, redis.api(), countingPublisher);
        NodeHealthMonitor monitor3 = new NodeHealthMonitor(
                vertx, node3Config, node3Sessions, redis.api(), countingPublisher);

        node1Sessions.createSession("iot-device-99", false)
                .compose(session -> {
                    session.setWillMessage(ClientSession.WillMessage.builder()
                            .topic("alerts/iot-device-99")
                            .payload("lost".getBytes(StandardCharsets.UTF_8))
                            .qos(1)
                            .retain(false)
                            .build());
                    return node1Sessions.updateSession(session);
                })
                .compose(v -> Future.all(
                        monitor2.handleNodeFailure("node-1"),
                        monitor3.handleNodeFailure("node-1")))
                .onComplete(ctx.succeeding(cf -> ctx.verify(() -> {
                    NodeHealthMonitor.FailoverResult r2 = cf.resultAt(0);
                    NodeHealthMonitor.FailoverResult r3 = cf.resultAt(1);
                    assertEquals(1, r2.cleanedConnections() + r3.cleanedConnections(),
                            "Across both surviving nodes, connection must be claimed exactly once");
                    assertEquals(1, r2.publishedWills() + r3.publishedWills(),
                            "Across both surviving nodes, LWT must be published exactly once");
                    assertEquals(1, publishCount.get(), "No duplicate LWT delivery allowed");
                    ctx.completeNow();
                })));

        assertTrue(ctx.awaitCompletion(5, TimeUnit.SECONDS));
    }

    @Test
    void cleanDisconnectClearsPersistedLwtAndPreventsFailoverDelivery(
            Vertx vertx, VertxTestContext ctx) throws Throwable {
        InMemoryRedisAPI redis = new InMemoryRedisAPI();
        AppConfig node1Config = createConfig("node-1");
        AppConfig node2Config = createConfig("node-2");

        RedisSessionManager node1Sessions = new RedisSessionManager(vertx, node1Config, redis.api());
        RedisSessionManager node2Sessions = new RedisSessionManager(vertx, node2Config, redis.api());
        SubscriptionManager node1Subs = SubscriptionManager.create(vertx, node1Config);

        AtomicInteger failoverWillCount = new AtomicInteger(0);
        AtomicInteger localWillCount = new AtomicInteger(0);
        PublishHandler localPublish = new PublishHandler(
                node1Sessions, node1Subs, new LocalRetainMessageStore(), null, new NoOpAclProvider(),
                new OutboundMessageDelivery(node1Sessions, node1Config), null, null) {
            @Override
            public Future<Void> publishInternal(String publisherClientId, String topic,
                    Buffer payload, MqttQoS qos, boolean retain) {
                localWillCount.incrementAndGet();
                return Future.succeededFuture();
            }
        };

        DisconnectHandler disconnectHandler = new DisconnectHandler(vertx, node1Sessions, node1Subs, localPublish);
        MqttEndpoint ep = fakeEndpoint("clean-disc-client", null, null);

        node1Sessions.createSession("clean-disc-client", false)
                .compose(session -> {
                    session.setEndpoint(ep);
                    session.setWillMessage(ClientSession.WillMessage.builder()
                            .topic("devices/clean-disc-client/lwt")
                            .payload("dead".getBytes(StandardCharsets.UTF_8))
                            .qos(1)
                            .retain(false)
                            .build());
                    return node1Sessions.updateSession(session).map(session);
                })
                .compose(session -> {
                    ctx.verify(() -> assertNotNull(
                            redis.getRaw(RedisSessionManager.LWT_KEY_PREFIX + "clean-disc-client")));
                    // Graceful disconnect (abnormal = false)
                    return disconnectHandler.handle(ep, session, false);
                })
                .compose(v -> {
                    ctx.verify(() -> {
                        assertEquals(0, localWillCount.get(), "Clean disconnect must not publish LWT locally");
                        assertNull(redis.getRaw(RedisSessionManager.LWT_KEY_PREFIX + "clean-disc-client"),
                                "Clean disconnect must clear persisted LWT key");
                        assertNull(redis.getRaw(RedisSessionManager.CONNECTION_KEY_PREFIX + "clean-disc-client"),
                                "Clean disconnect must delete connection key");
                    });
                    NodeHealthMonitor monitor = new NodeHealthMonitor(
                            vertx, node2Config, node2Sessions, redis.api(),
                            (cid, topic, payload, qos, retain) -> {
                                failoverWillCount.incrementAndGet();
                                return Future.succeededFuture();
                            });
                    return monitor.handleNodeFailure("node-1");
                })
                .onComplete(ctx.succeeding(result -> ctx.verify(() -> {
                    assertEquals(0, result.cleanedConnections());
                    assertEquals(0, result.publishedWills());
                    assertEquals(0, failoverWillCount.get(),
                            "Node failure after clean disconnect must not publish LWT");
                    ctx.completeNow();
                })));

        assertTrue(ctx.awaitCompletion(5, TimeUnit.SECONDS));
    }

    @Test
    void handleNodeFailurePublishesFallbackLwtFromSessionWhenDedicatedLwtKeyAbsent(
            Vertx vertx, VertxTestContext ctx) throws Throwable {
        InMemoryRedisAPI redis = new InMemoryRedisAPI();
        AppConfig node1Config = createConfig("node-1");
        AppConfig node2Config = createConfig("node-2");

        RedisSessionManager node1Sessions = new RedisSessionManager(vertx, node1Config, redis.api());
        RedisSessionManager node2Sessions = new RedisSessionManager(vertx, node2Config, redis.api());

        List<String> publishedTopics = new CopyOnWriteArrayList<>();

        node1Sessions.createSession("legacy-client", false)
                .compose(session -> {
                    session.setWillMessage(ClientSession.WillMessage.builder()
                            .topic("legacy/lwt")
                            .payload("bye".getBytes(StandardCharsets.UTF_8))
                            .qos(0)
                            .retain(false)
                            .build());
                    return node1Sessions.updateSession(session);
                })
                // Remove dedicated LWT key to simulate fallback path from dynamq:session:<clientId>
                .compose(v -> redis.api().del(List.of(RedisSessionManager.LWT_KEY_PREFIX + "legacy-client")))
                .compose(v -> {
                    NodeHealthMonitor monitor = new NodeHealthMonitor(
                            vertx, node2Config, node2Sessions, redis.api(),
                            (cid, topic, payload, qos, retain) -> {
                                publishedTopics.add(topic + ":" + payload.toString(StandardCharsets.UTF_8));
                                return Future.succeededFuture();
                            });
                    return monitor.handleNodeFailure("node-1");
                })
                .onComplete(ctx.succeeding(result -> ctx.verify(() -> {
                    assertEquals(1, result.cleanedConnections());
                    assertEquals(1, result.publishedWills());
                    assertEquals(List.of("legacy/lwt:bye"), publishedTopics);
                    ctx.completeNow();
                })));

        assertTrue(ctx.awaitCompletion(5, TimeUnit.SECONDS));
    }

    @Test
    void reconnectWithoutWillClearsStaleWillMessageInConnectHandler(
            Vertx vertx, VertxTestContext ctx) throws Throwable {
        InMemoryRedisAPI redis = new InMemoryRedisAPI();
        AppConfig config = createConfig("node-1");
        RedisSessionManager sessionManager = new RedisSessionManager(vertx, config, redis.api());
        SubscriptionManager subManager = SubscriptionManager.create(vertx, config);
        ConnectHandler connectHandler = new ConnectHandler(
                vertx, sessionManager, subManager, config, new NoOpAuthProvider(), new NoOpAclProvider());
        ConcurrentHashMap<String, ClientSession> localSessions = new ConcurrentHashMap<>();

        // Seed persistent session with a will message, then disconnect without clearing session
        sessionManager.createSession("reconnect-no-will", false)
                .compose(s -> {
                    s.setWillMessage(ClientSession.WillMessage.builder()
                            .topic("old/will")
                            .payload("stale".getBytes(StandardCharsets.UTF_8))
                            .qos(1)
                            .retain(false)
                            .build());
                    return sessionManager.updateSession(s);
                })
                .compose(v -> redis.api().del(List.of(RedisSessionManager.CONNECTION_KEY_PREFIX + "reconnect-no-will")))
                .compose(v -> connectHandler.handle(fakeEndpoint("reconnect-no-will", null, null), localSessions))
                .onComplete(ctx.succeeding(reconnected -> vertx.setTimer(100, id -> ctx.verify(() -> {
                    assertNull(reconnected.getWillMessage(),
                            "Reconnecting without a Will flag must clear any stale WillMessage");
                    assertNull(redis.getRaw(RedisSessionManager.LWT_KEY_PREFIX + "reconnect-no-will"),
                            "Reconnecting without a Will flag must remove stale LWT key in Redis");
                    ctx.completeNow();
                }))));

        assertTrue(ctx.awaitCompletion(5, TimeUnit.SECONDS));
    }
}
