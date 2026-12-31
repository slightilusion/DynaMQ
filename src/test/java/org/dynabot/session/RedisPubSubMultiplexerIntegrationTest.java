package org.dynabot.session;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.Json;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import io.vertx.mqtt.MqttEndpoint;
import org.dynabot.TestConfigs;
import org.dynabot.acl.AclProvider;
import org.dynabot.acl.AclRule;
import org.dynabot.acl.RedisAclProvider;
import org.dynabot.cluster.ClusterMessageRouter;
import org.dynabot.config.AppConfig;
import org.dynabot.retain.RedisRetainMessageStore;
import org.dynabot.retain.RetainedMessage;
import org.dynabot.routing.DataRoute;
import org.dynabot.routing.RouteManager;
import org.dynabot.subscription.RedisSubscriptionManager;
import org.dynabot.subscription.SubscriptionManager;
import org.dynabot.testutil.FakeRedisSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(VertxExtension.class)
class RedisPubSubMultiplexerIntegrationTest {

    private Vertx activeVertx;

    @AfterEach
    void tearDown() {
        if (activeVertx != null) {
            ResilientRedisClient.closeShared(activeVertx);
            activeVertx = null;
        }
    }

    private AppConfig createRedisClusterConfig(String nodeName) {
        JsonObject raw = new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("redis", new JsonObject()
                                .put("enabled", true)
                                .put("connection-string", "redis://127.0.0.1:6379"))
                        .put("cluster", new JsonObject()
                                .put("enabled", true)
                                .put("node-name", nodeName))
                        .put("acl", new JsonObject()
                                .put("enabled", true)
                                .put("provider", "redis")
                                .put("default-allow", false)));
        return new AppConfig(TestConfigs.withTestSecurity(raw));
    }

    @Test
    void multipleRouteManagersShareOnePubSubConnectionAndSyncAfterReconnect(Vertx vertx, VertxTestContext testContext)
            throws Throwable {
        this.activeVertx = vertx;
        ResilientRedisClientTestHelper.ControllableClusterRedis harness =
                ResilientRedisClientTestHelper.installShared(vertx, 10L, 25L);
        AppConfig config = createRedisClusterConfig("node-a");

        RouteManager rm1 = new RouteManager(vertx, config);
        RouteManager rm2 = new RouteManager(vertx, config);

        assertEquals(1, harness.pubSubClientCreates.get(),
                "Multiple RouteManager instances must share a single Pub/Sub Redis client");
        assertEquals(1, harness.pubSubConnections.size(),
                "Multiple RouteManager instances must share a single Pub/Sub connection");

        // Write a route directly to Redis while simulating a disconnect
        DataRoute reconnectRoute = DataRoute.builder()
                .id("route-reconnect")
                .mqttTopicPattern("sensors/+/temp")
                .kafkaTopic("sensor-temps")
                .enabled(true)
                .build();
        harness.inMemory.api().hset(List.of("dynamq:routes", reconnectRoute.getId(), Json.encode(reconnectRoute)));

        FakeRedisSupport.ControllableRedisConnection firstConn = harness.latestPubSubConnection();
        firstConn.triggerEnd();

        vertx.setTimer(120, id -> testContext.verify(() -> {
            assertEquals(2, harness.pubSubConnections.size(), "Shared Pub/Sub should have reconnected");
            assertTrue(firstConn.isClosed(), "Stale Pub/Sub connection must be closed on disconnect");
            assertNotNull(rm1.getRoute("route-reconnect"), "rm1 must reload routes on Pub/Sub reconnect");
            assertNotNull(rm2.getRoute("route-reconnect"), "rm2 must reload routes on Pub/Sub reconnect");

            // Now add another route and push a Pub/Sub sync event from another instance
            DataRoute postReconnectRoute = DataRoute.builder()
                    .id("route-post")
                    .mqttTopicPattern("devices/+/status")
                    .kafkaTopic("device-status")
                    .enabled(true)
                    .build();
            harness.inMemory.api().hset(List.of("dynamq:routes", postReconnectRoute.getId(),
                    Json.encode(postReconnectRoute)));

            String syncPayload = new JsonObject()
                    .put("action", "save")
                    .put("routeId", postReconnectRoute.getId())
                    .put("sourceNode", "node-b")
                    .put("sourceInstance", "external-instance")
                    .encode();
            harness.latestPubSubConnection().triggerMessage("dynamq:routes:sync", syncPayload);

            assertNotNull(rm1.getRoute("route-post"), "rm1 must receive route sync events after reconnect");
            assertNotNull(rm2.getRoute("route-post"), "rm2 must receive route sync events after reconnect");

            // Self-origin filtering: message from rm1 is ignored by rm1, processed by rm2
            DataRoute rm1OnlyUpdate = DataRoute.builder()
                    .id("route-self-check")
                    .mqttTopicPattern("self/check")
                    .kafkaTopic("self-topic")
                    .enabled(true)
                    .build();
            harness.inMemory.api().hset(List.of("dynamq:routes", rm1OnlyUpdate.getId(), Json.encode(rm1OnlyUpdate)));

            String selfPayload = new JsonObject()
                    .put("action", "save")
                    .put("routeId", rm1OnlyUpdate.getId())
                    .put("sourceNode", "node-a")
                    .put("sourceInstance", rm1.getInstanceId())
                    .encode();
            harness.latestPubSubConnection().triggerMessage("dynamq:routes:sync", selfPayload);

            assertNull(rm1.getRoute("route-self-check"), "rm1 must ignore its own route sync message");
            assertNotNull(rm2.getRoute("route-self-check"), "rm2 must process route sync message from rm1");

            rm1.stop();
            rm2.stop();
            testContext.completeNow();
        }));

        assertTrue(testContext.awaitCompletion(5, TimeUnit.SECONDS));
    }

    @Test
    void aclRouteAndRetainConsumersReconcileCachesImmediatelyAfterPubSubReconnect(
            Vertx vertx, VertxTestContext testContext) throws Throwable {
        this.activeVertx = vertx;
        ResilientRedisClientTestHelper.ControllableClusterRedis harness =
                ResilientRedisClientTestHelper.installShared(vertx, 10L, 25L);
        AppConfig config = createRedisClusterConfig("node-1");

        RedisAclProvider aclProvider = new RedisAclProvider(vertx, config);
        RouteManager routeManager = new RouteManager(vertx, config);
        RedisRetainMessageStore retainStore = new RedisRetainMessageStore(vertx, config);

        assertEquals(1, harness.pubSubConnections.size(),
                "ACL, RouteManager, and RetainStore must share one Pub/Sub connection");

        // Populate retain localCache with v1
        retainStore.store("factory/line1/status", Buffer.buffer("v1"), 1)
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);

        // Verify initial states before disconnect
        assertFalse(aclProvider.checkPermission("c1", "u1", AclProvider.ACTION_PUBLISH, "telemetry/1")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS));
        assertNull(routeManager.getRoute("r-reconcile"));

        // Mutate Redis directly (simulating updates from another node missed during disconnect)
        ObjectMapper mapper = new ObjectMapper();
        AclRule allowRule = AclRule.builder()
                .id("acl-reconcile-1")
                .clientIdPattern("*")
                .usernamePattern("*")
                .action(AclProvider.ACTION_PUBLISH)
                .topicPattern("telemetry/+")
                .allow(true)
                .priority(100)
                .build();
        harness.inMemory.api().hset(List.of(RedisAclProvider.ACL_RULES_HASH_KEY, allowRule.getId(),
                mapper.writeValueAsString(allowRule)));

        DataRoute newRoute = DataRoute.builder()
                .id("r-reconcile")
                .mqttTopicPattern("telemetry/+")
                .kafkaTopic("telemetry")
                .enabled(true)
                .build();
        harness.inMemory.api().hset(List.of("dynamq:routes", newRoute.getId(), Json.encode(newRoute)));

        RetainedMessage v2 = RetainedMessage.builder()
                .topic("factory/line1/status")
                .payload("v2-from-other-node".getBytes(StandardCharsets.UTF_8))
                .qos(1)
                .timestamp(System.currentTimeMillis())
                .build();
        harness.inMemory.api().set(List.of("dynamq:retain:factory/line1/status", mapper.writeValueAsString(v2)));

        // Before reconnect, retainStore still serves stale v1 from localCache
        Optional<RetainedMessage> beforeReconnect = retainStore.get("factory/line1/status")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        assertTrue(beforeReconnect.isPresent());
        assertEquals("v1", new String(beforeReconnect.get().getPayload(), StandardCharsets.UTF_8));

        // Trigger Pub/Sub disconnect via exceptionHandler
        harness.latestPubSubConnection().triggerException(new RuntimeException("redis failover"));

        vertx.setTimer(120, id -> testContext.verify(() -> {
            assertEquals(2, harness.pubSubConnections.size(), "Shared Pub/Sub should have reconnected");

            // 1. RedisAclProvider reloaded ACL rules on reconnect
            Boolean allowed = aclProvider.checkPermission("c1", "u1", AclProvider.ACTION_PUBLISH, "telemetry/1")
                    .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
            assertTrue(allowed, "RedisAclProvider must reload ACL rules immediately after Pub/Sub reconnect");

            // 2. RouteManager reloaded routes on reconnect
            assertNotNull(routeManager.getRoute("r-reconcile"),
                    "RouteManager must reload routes immediately after Pub/Sub reconnect");

            // 3. RedisRetainMessageStore cleared localCache on reconnect so get() fetches fresh v2 from Redis
            Optional<RetainedMessage> afterReconnect = retainStore.get("factory/line1/status")
                    .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
            assertTrue(afterReconnect.isPresent());
            assertEquals("v2-from-other-node",
                    new String(afterReconnect.get().getPayload(), StandardCharsets.UTF_8),
                    "RedisRetainMessageStore must clear localCache on Pub/Sub reconnect");

            aclProvider.stop();
            routeManager.stop();
            retainStore.stop();
            testContext.completeNow();
        }));

        assertTrue(testContext.awaitCompletion(5, TimeUnit.SECONDS));
    }

    @Test
    void clusterRouterSessionManagerAndSubscriptionManagerResumeAfterDisconnectAndIsolateStop(
            Vertx vertx, VertxTestContext testContext) throws Throwable {
        this.activeVertx = vertx;
        ResilientRedisClientTestHelper.ControllableClusterRedis harness =
                ResilientRedisClientTestHelper.installShared(vertx, 10L, 25L);
        AppConfig config = createRedisClusterConfig("node-1");

        RedisSessionManager sessionManager = new RedisSessionManager(vertx, config);
        sessionManager.subscribeToKickCommands();
        // Calling subscribeToKickCommands again must be idempotent
        sessionManager.subscribeToKickCommands();

        RedisSubscriptionManager redisSubManager = new RedisSubscriptionManager(vertx, config);

        // Prepare a local connected session to verify ClusterMessageRouter delivery
        List<String> deliveredTopics = new CopyOnWriteArrayList<>();
        MqttEndpoint fakeEndpoint = (MqttEndpoint) Proxy.newProxyInstance(
                MqttEndpoint.class.getClassLoader(),
                new Class<?>[]{MqttEndpoint.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "isConnected":
                            return true;
                        case "publish":
                            deliveredTopics.add((String) args[0]);
                            return Future.succeededFuture(1);
                        case "clientIdentifier":
                            return "client-local";
                        default:
                            return null;
                    }
                });

        ClientSession localSession = sessionManager.createSession("client-local", true)
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        localSession.setEndpoint(fakeEndpoint);

        SubscriptionManager localSubManager = SubscriptionManager.create(vertx);
        localSubManager.addSubscription("client-local", "alerts/#", 1);

        ClusterMessageRouter router = new ClusterMessageRouter(vertx, sessionManager, localSubManager, config);

        // Listen for kick commands dispatched to Vert.x EventBus
        AtomicReference<JsonObject> receivedKick = new AtomicReference<>();
        vertx.eventBus().<JsonObject>consumer("mqtt.disconnect.client-kicked", msg -> receivedKick.set(msg.body()));

        assertEquals(1, harness.pubSubConnections.size(),
                "ClusterMessageRouter, RedisSessionManager, and RedisSubscriptionManager must share one Pub/Sub connection");

        // Trigger disconnect and wait for reconnect
        harness.latestPubSubConnection().triggerEnd();

        vertx.setTimer(120, id -> testContext.verify(() -> {
            assertEquals(2, harness.pubSubConnections.size(), "Shared Pub/Sub must reconnect");
            FakeRedisSupport.ControllableRedisConnection reconnected = harness.latestPubSubConnection();

            // 1. Verify ClusterMessageRouter resumes receiving publish messages after reconnect
            String publishPayload = new JsonObject()
                    .put("topic", "alerts/fire")
                    .put("payload", Base64.getEncoder().encodeToString("smoke".getBytes(StandardCharsets.UTF_8)))
                    .put("qos", 1)
                    .put("retain", false)
                    .put("sourceNode", "node-2")
                    .encode();
            reconnected.triggerMessage("dynamq:cluster:publish", publishPayload);

            // Self-origin publish must still be ignored
            String selfPublish = new JsonObject()
                    .put("topic", "alerts/self")
                    .put("payload", Base64.getEncoder().encodeToString("ignored".getBytes(StandardCharsets.UTF_8)))
                    .put("qos", 0)
                    .put("retain", false)
                    .put("sourceNode", "node-1")
                    .encode();
            reconnected.triggerMessage("dynamq:cluster:publish", selfPublish);

            // 2. Verify RedisSessionManager resumes receiving kick commands after reconnect
            String kickPayload = new JsonObject()
                    .put("action", "kick")
                    .put("clientId", "client-kicked")
                    .put("connectionId", "conn-epoch-1")
                    .put("targetNode", "node-1")
                    .put("sourceNode", "node-2")
                    .encode();
            reconnected.triggerMessage("dynamq:cluster:kick", kickPayload);

            // 3. Verify RedisSubscriptionManager resumes receiving updates after reconnect
            String subUpdate = new JsonObject()
                    .put("action", "add")
                    .put("clientId", "remote-client")
                    .put("topicFilter", "metrics/+")
                    .put("qos", 1)
                    .put("sourceNode", "node-2")
                    .encode();
            reconnected.triggerMessage("dynamq:subscriptions:channel", subUpdate);
            Map<String, Integer> matched = redisSubManager.findMatchingSubscribers("metrics/cpu");
            assertEquals(1, matched.size(), "RedisSubscriptionManager must receive updates after reconnect");
            assertEquals(1, matched.get("remote-client"));

            // Stop sessionManager and redisSubManager: router must remain active on the shared connection
            sessionManager.stop();
            redisSubManager.stop();

            String postStopPublish = new JsonObject()
                    .put("topic", "alerts/after-stop")
                    .put("payload", Base64.getEncoder().encodeToString("ok".getBytes(StandardCharsets.UTF_8)))
                    .put("qos", 0)
                    .put("retain", false)
                    .put("sourceNode", "node-2")
                    .encode();
            reconnected.triggerMessage("dynamq:cluster:publish", postStopPublish);

            // Wait briefly for event bus kick delivery
            vertx.setTimer(50, id2 -> testContext.verify(() -> {
                assertTrue(deliveredTopics.contains("alerts/fire"),
                        "ClusterMessageRouter must deliver publish messages after reconnect");
                assertFalse(deliveredTopics.contains("alerts/self"),
                        "ClusterMessageRouter must preserve self-origin filtering");
                assertTrue(deliveredTopics.contains("alerts/after-stop"),
                        "Stopping other consumers must not break ClusterMessageRouter on shared connection");
                assertNotNull(receivedKick.get(),
                        "RedisSessionManager must deliver kick commands after reconnect");
                assertEquals("client-kicked", receivedKick.get().getString("clientId"));

                router.stop();
                testContext.completeNow();
            }));
        }));

        assertTrue(testContext.awaitCompletion(5, TimeUnit.SECONDS));
    }
}
