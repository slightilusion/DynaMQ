package org.dynabot.mqtt;

import io.netty.handler.codec.mqtt.MqttConnectReturnCode;
import io.netty.handler.codec.mqtt.MqttQoS;
import io.vertx.core.DeploymentOptions;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import io.vertx.mqtt.MqttAuth;
import io.vertx.mqtt.MqttClient;
import io.vertx.mqtt.MqttClientOptions;
import io.vertx.mqtt.MqttEndpoint;
import io.vertx.mqtt.MqttTopicSubscription;
import io.vertx.mqtt.MqttWill;
import io.vertx.mqtt.messages.MqttPublishMessage;
import io.vertx.mqtt.messages.MqttSubscribeMessage;
import org.dynabot.acl.AclProvider;
import org.dynabot.acl.SimpleAclProvider;
import org.dynabot.auth.NoOpAuthProvider;
import org.dynabot.config.AppConfig;
import org.dynabot.mqtt.handler.ConnectHandler;
import org.dynabot.mqtt.handler.PublishHandler;
import org.dynabot.mqtt.handler.SubscribeHandler;
import org.dynabot.retain.LocalRetainMessageStore;
import org.dynabot.session.ClientSession;
import org.dynabot.session.LocalSessionManager;
import org.dynabot.subscription.SubscriptionManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.lang.reflect.Proxy;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(VertxExtension.class)
class MqttAclEnforcementTest {

    @Test
    void connectHandlerEnforcesActionConnectAndWillPublishAcl(Vertx vertx, VertxTestContext testContext) {
        JsonObject cfgJson = new JsonObject().put("dynamq", new JsonObject()
                .put("redis", new JsonObject().put("enabled", false))
                .put("kafka", new JsonObject().put("enabled", false))
                .put("acl", new JsonObject()
                        .put("enabled", true)
                        .put("provider", "simple")
                        .put("default-allow", false)
                        .put("rules", new JsonArray()
                                .add(new JsonObject()
                                        .put("id", "deny-banned-connect")
                                        .put("clientId", "banned-*")
                                        .put("action", "connect")
                                        .put("allow", false)
                                        .put("priority", 100))
                                .add(new JsonObject()
                                        .put("id", "allow-connect")
                                        .put("clientId", "*")
                                        .put("action", "connect")
                                        .put("allow", true)
                                        .put("priority", 10))
                                .add(new JsonObject()
                                        .put("id", "allow-own-will")
                                        .put("clientId", "*")
                                        .put("action", "publish")
                                        .put("topic", "status/${clientId}")
                                        .put("allow", true)
                                        .put("priority", 10)))));

        AppConfig config = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(cfgJson));
        LocalSessionManager sessionManager = new LocalSessionManager();
        SubscriptionManager subscriptionManager = SubscriptionManager.create(vertx);
        SimpleAclProvider aclProvider = new SimpleAclProvider(config);
        ConnectHandler connectHandler = new ConnectHandler(
                vertx, sessionManager, subscriptionManager, config, new NoOpAuthProvider(), aclProvider);
        ConcurrentHashMap<String, ClientSession> localSessions = new ConcurrentHashMap<>();

        // 1. Client denied ACTION_CONNECT
        AtomicReference<MqttConnectReturnCode> rejectedCode1 = new AtomicReference<>();
        MqttEndpoint bannedEndpoint = fakeEndpoint("banned-1", "u1", null, rejectedCode1, new CopyOnWriteArrayList<>());

        // 2. Client allowed ACTION_CONNECT, but denied Will topic ACTION_PUBLISH
        AtomicReference<MqttConnectReturnCode> rejectedCode2 = new AtomicReference<>();
        MqttWill forbiddenWill = new MqttWill(true, "status/other-client", Buffer.buffer("offline"), 1, false,
                io.netty.handler.codec.mqtt.MqttProperties.NO_PROPERTIES);
        MqttEndpoint badWillEndpoint = fakeEndpoint("dev-1", "u1", forbiddenWill, rejectedCode2, new CopyOnWriteArrayList<>());

        // 3. Client allowed ACTION_CONNECT and allowed Will topic ACTION_PUBLISH
        AtomicReference<MqttConnectReturnCode> rejectedCode3 = new AtomicReference<>();
        MqttWill allowedWill = new MqttWill(true, "status/dev-1", Buffer.buffer("offline"), 1, false,
                io.netty.handler.codec.mqtt.MqttProperties.NO_PROPERTIES);
        MqttEndpoint okEndpoint = fakeEndpoint("dev-1", "u1", allowedWill, rejectedCode3, new CopyOnWriteArrayList<>());

        connectHandler.handle(bannedEndpoint, localSessions)
                .recover(err -> {
                    assertEquals(MqttConnectReturnCode.CONNECTION_REFUSED_NOT_AUTHORIZED, rejectedCode1.get());
                    return Future.succeededFuture(null);
                })
                .compose(ignored -> connectHandler.handle(badWillEndpoint, localSessions)
                        .recover(err -> {
                            assertEquals(MqttConnectReturnCode.CONNECTION_REFUSED_NOT_AUTHORIZED, rejectedCode2.get());
                            return Future.succeededFuture(null);
                        }))
                .compose(ignored -> connectHandler.handle(okEndpoint, localSessions))
                .onComplete(testContext.succeeding(session -> testContext.verify(() -> {
                    assertNotNull(session);
                    assertNull(rejectedCode3.get());
                    assertEquals("status/dev-1", session.getWillMessage().getTopic());
                    testContext.completeNow();
                })));
    }

    @Test
    void publishAndSubscribeHandlersEnforceDeliveryTimeAclForLiveAndRetainedMessages(
            Vertx vertx, VertxTestContext testContext) {
        JsonObject cfgJson = new JsonObject().put("dynamq", new JsonObject()
                .put("redis", new JsonObject().put("enabled", false))
                .put("kafka", new JsonObject().put("enabled", false))
                .put("acl", new JsonObject()
                        .put("enabled", true)
                        .put("provider", "simple")
                        .put("default-allow", true)
                        .put("rules", new JsonArray()
                                .add(new JsonObject()
                                        .put("id", "deny-secret-sub")
                                        .put("action", "subscribe")
                                        .put("topic", "sensors/secret/#")
                                        .put("allow", false)
                                        .put("priority", 100)))));

        AppConfig config = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(cfgJson));
        LocalSessionManager sessionManager = new LocalSessionManager();
        SubscriptionManager subscriptionManager = SubscriptionManager.create(vertx);
        LocalRetainMessageStore retainStore = new LocalRetainMessageStore();
        SimpleAclProvider aclProvider = new SimpleAclProvider(config);

        PublishHandler publishHandler = new PublishHandler(
                vertx, sessionManager, subscriptionManager, config, retainStore, null, aclProvider, null);
        SubscribeHandler subscribeHandler = new SubscribeHandler(
                vertx, sessionManager, subscriptionManager, retainStore, aclProvider);

        List<String> deliveredTopics = new CopyOnWriteArrayList<>();
        MqttEndpoint subEndpoint = fakeEndpoint("sub-1", "tenant1", null, new AtomicReference<>(), deliveredTopics);
        MqttEndpoint pubEndpoint = fakeEndpoint("pub-1", "admin", null, new AtomicReference<>(), new CopyOnWriteArrayList<>());

        // Pre-populate retained messages (one allowed, one denied)
        retainStore.store("sensors/public/temp", Buffer.buffer("22C"), 0);
        retainStore.store("sensors/secret/temp", Buffer.buffer("classified"), 0);

        // Create subscriber session & simulate existing broad '#' subscription (e.g. subscribed before deny rule reload)
        sessionManager.createSession("sub-1", true)
                .compose(subSession -> {
                    subSession.setEndpoint(subEndpoint);
                    subSession.setUsername("tenant1");
                    subSession.addSubscription("#", 0);
                    subscriptionManager.addSubscription("sub-1", "#", 0);

                    return sessionManager.createSession("pub-1", true)
                            .compose(pubSession -> {
                                pubSession.setEndpoint(pubEndpoint);
                                pubSession.setUsername("admin");

                                // Publish to denied concrete topic and allowed concrete topic
                                MqttPublishMessage secretMsg = fakePublishMessage("sensors/secret/temp", "secret");
                                MqttPublishMessage publicMsg = fakePublishMessage("sensors/public/temp", "23C");

                                return publishHandler.handle(pubEndpoint, pubSession, secretMsg)
                                        .compose(v -> publishHandler.handle(pubEndpoint, pubSession, publicMsg))
                                        .compose(v -> {
                                            // Also test SubscribeHandler:
                                            // 1) Broad subscribe to "sensors/#" must be rejected by wildcard overlap
                                            List<MqttQoS> subackQos = new CopyOnWriteArrayList<>();
                                            MqttEndpoint subEndpoint2 = fakeEndpointWithSuback(
                                                    "sub-2", "tenant1", deliveredTopics, subackQos);
                                            return sessionManager.createSession("sub-2", true)
                                                    .compose(subSession2 -> {
                                                        subSession2.setEndpoint(subEndpoint2);
                                                        subSession2.setUsername("tenant1");
                                                        return subscribeHandler.handle(subEndpoint2, subSession2,
                                                                fakeSubscribeMessage("sensors/#", MqttQoS.AT_LEAST_ONCE))
                                                                .map(ignored -> subackQos);
                                                    });
                                        });
                            });
                })
                .onComplete(testContext.succeeding(subackQos -> testContext.verify(() -> {
                    // Wait briefly for async delivery callbacks on event loop
                    vertx.setTimer(150, id -> testContext.verify(() -> {
                        assertTrue(deliveredTopics.contains("sensors/public/temp"),
                                "Allowed topic sensors/public/temp must be delivered");
                        assertFalse(deliveredTopics.contains("sensors/secret/temp"),
                                "Denied topic sensors/secret/temp must NEVER be delivered");
                        assertEquals(List.of(MqttQoS.FAILURE), subackQos,
                                "SUBSCRIBE sensors/# overlapping deny rule must return FAILURE");
                        testContext.completeNow();
                    }));
                })));
    }

    @Test
    void subscribeHandlerFiltersRetainedMessagesPerConcreteTopic(Vertx vertx, VertxTestContext testContext) {
        // Custom AclProvider that allows SUBSCRIBE "sensors/#" at subscribe time,
        // but denies delivery of concrete topic "sensors/secret/temp"
        AclProvider deliveryOnlyAcl = new AclProvider() {
            @Override
            public Future<Boolean> checkPermission(String clientId, String username, String action, String topic) {
                if (ACTION_SUBSCRIBE.equals(action) && "sensors/secret/temp".equals(topic)) {
                    return Future.succeededFuture(false);
                }
                return Future.succeededFuture(true);
            }

            @Override
            public Future<Void> reload() {
                return Future.succeededFuture();
            }

            @Override
            public Future<Void> addRule(org.dynabot.acl.AclRule rule) {
                return Future.succeededFuture();
            }

            @Override
            public Future<Void> removeRule(String ruleId) {
                return Future.succeededFuture();
            }
        };

        LocalSessionManager sessionManager = new LocalSessionManager();
        SubscriptionManager subscriptionManager = SubscriptionManager.create(vertx);
        LocalRetainMessageStore retainStore = new LocalRetainMessageStore();
        retainStore.store("sensors/public/temp", Buffer.buffer("21C"), 0);
        retainStore.store("sensors/secret/temp", Buffer.buffer("top-secret"), 0);

        SubscribeHandler subscribeHandler = new SubscribeHandler(
                vertx, sessionManager, subscriptionManager, retainStore, deliveryOnlyAcl);

        List<String> deliveredTopics = new CopyOnWriteArrayList<>();
        List<MqttQoS> subackQos = new CopyOnWriteArrayList<>();
        MqttEndpoint endpoint = fakeEndpointWithSuback("sub-ret", "u1", deliveredTopics, subackQos);

        sessionManager.createSession("sub-ret", true)
                .compose(session -> {
                    session.setEndpoint(endpoint);
                    session.setUsername("u1");
                    return subscribeHandler.handle(endpoint, session,
                            fakeSubscribeMessage("sensors/#", MqttQoS.AT_MOST_ONCE));
                })
                .onComplete(testContext.succeeding(v -> vertx.setTimer(150, id -> testContext.verify(() -> {
                    assertEquals(List.of(MqttQoS.AT_MOST_ONCE), subackQos);
                    assertTrue(deliveredTopics.contains("sensors/public/temp"),
                            "Allowed retained topic must be delivered");
                    assertFalse(deliveredTopics.contains("sensors/secret/temp"),
                            "Denied retained topic must NOT be delivered");
                    testContext.completeNow();
                }))));
    }

    @Test
    void brokerEventBusDeliveryHandlersEnforceDeliveryTimeAcl(Vertx vertx, VertxTestContext testContext)
            throws Exception {
        int port = findFreePort();
        JsonObject cfg = new JsonObject().put("dynamq", new JsonObject()
                .put("server", new JsonObject()
                        .put("port", port)
                        .put("plaintext-enabled", true))
                .put("cluster", new JsonObject()
                        .put("enabled", false)
                        .put("node-name", "test-node"))
                .put("redis", new JsonObject().put("enabled", false))
                .put("kafka", new JsonObject().put("enabled", false))
                .put("auth", new JsonObject().put("enabled", false))
                .put("acl", new JsonObject()
                        .put("enabled", true)
                        .put("provider", "simple")
                        .put("default-allow", true)
                        .put("rules", new JsonArray()
                                .add(new JsonObject()
                                        .put("id", "deny-secret")
                                        .put("action", "subscribe")
                                        .put("topic", "sensors/secret/#")
                                        .put("allow", false)
                                        .put("priority", 100)))));

        List<String> receivedTopics = new CopyOnWriteArrayList<>();
        Promise<Void> subackPromise = Promise.promise();
        Promise<Void> expectedReceived = Promise.promise();

        vertx.deployVerticle(new MqttBrokerVerticle(), new DeploymentOptions().setConfig(org.dynabot.TestConfigs.withTestSecurity(cfg)))
                .compose(depId -> {
                    MqttClient client = MqttClient.create(vertx,
                            new MqttClientOptions().setClientId("eb-sub").setCleanSession(true));
                    client.publishHandler(msg -> {
                        receivedTopics.add(msg.topicName());
                        if (receivedTopics.contains("sensors/public/local")
                                && receivedTopics.contains("sensors/public/direct")) {
                            expectedReceived.tryComplete();
                        }
                    });
                    client.subscribeCompletionHandler(suback -> subackPromise.tryComplete());
                    return client.connect(port, "127.0.0.1")
                            .compose(connack -> client.subscribe("sensors/public/#", 0))
                            .compose(packetId -> subackPromise.future())
                            .compose(v -> {
                                // Publish via mqtt.local.publish and mqtt.deliver.test-node for both allowed & denied
                                vertx.eventBus().publish("mqtt.local.publish", new JsonObject()
                                        .put("topic", "sensors/public/local")
                                        .put("payload", "ok".getBytes())
                                        .put("qos", 0)
                                        .put("retain", false)
                                        .put("excludeClientId", "other"));
                                vertx.eventBus().publish("mqtt.deliver.test-node", new JsonObject()
                                        .put("clientId", "eb-sub")
                                        .put("topic", "sensors/secret/direct")
                                        .put("payload", "blocked".getBytes())
                                        .put("qos", 0));
                                vertx.eventBus().publish("mqtt.deliver.test-node", new JsonObject()
                                        .put("clientId", "eb-sub")
                                        .put("topic", "sensors/public/direct")
                                        .put("payload", "allowed".getBytes())
                                        .put("qos", 0));
                                long timeoutTimerId = vertx.setTimer(5000, tid -> expectedReceived.tryFail(
                                        "Timed out waiting for allowed topics; received=" + receivedTopics));
                                return expectedReceived.future()
                                        .onComplete(ar -> vertx.cancelTimer(timeoutTimerId))
                                        .map(client);
                            });
                })
                .onComplete(testContext.succeeding(client -> vertx.setTimer(150, id -> testContext.verify(() -> {
                    assertTrue(receivedTopics.contains("sensors/public/local"));
                    assertTrue(receivedTopics.contains("sensors/public/direct"));
                    assertFalse(receivedTopics.contains("sensors/secret/direct"),
                            "Direct delivery to denied topic must be blocked by ACL");
                    client.disconnect().onComplete(ar -> testContext.completeNow());
                }))));
    }

    private static int findFreePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static MqttEndpoint fakeEndpoint(String clientId, String username, MqttWill will,
            AtomicReference<MqttConnectReturnCode> rejectedCode, List<String> publishedTopics) {
        return fakeEndpointInternal(clientId, username, will, rejectedCode, publishedTopics, new ArrayList<>());
    }

    private static MqttEndpoint fakeEndpointWithSuback(String clientId, String username,
            List<String> publishedTopics, List<MqttQoS> subackQos) {
        return fakeEndpointInternal(clientId, username, null, new AtomicReference<>(), publishedTopics, subackQos);
    }

    @SuppressWarnings("unchecked")
    private static MqttEndpoint fakeEndpointInternal(String clientId, String username, MqttWill will,
            AtomicReference<MqttConnectReturnCode> rejectedCode, List<String> publishedTopics,
            List<MqttQoS> subackQos) {
        MqttAuth auth = username != null ? new MqttAuth(username, "pass") : null;
        return (MqttEndpoint) Proxy.newProxyInstance(
                MqttEndpoint.class.getClassLoader(),
                new Class<?>[]{MqttEndpoint.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "clientIdentifier" -> clientId;
                    case "isCleanSession" -> true;
                    case "auth" -> auth;
                    case "will" -> will;
                    case "keepAliveTimeSeconds" -> 60;
                    case "isConnected" -> true;
                    case "reject" -> {
                        if (args != null && args.length > 0 && args[0] instanceof MqttConnectReturnCode code) {
                            rejectedCode.set(code);
                        }
                        yield proxy;
                    }
                    case "accept" -> proxy;
                    case "publish" -> {
                        if (args != null && args.length > 0 && args[0] instanceof String topic) {
                            publishedTopics.add(topic);
                        }
                        yield Future.succeededFuture(1);
                    }
                    case "subscribeAcknowledge" -> {
                        if (args != null && args.length >= 2 && args[1] instanceof List<?> list) {
                            subackQos.addAll((List<MqttQoS>) list);
                        }
                        yield proxy;
                    }
                    case "publishAcknowledge", "publishReceived" -> proxy;
                    default -> null;
                });
    }

    private static MqttPublishMessage fakePublishMessage(String topic, String payload) {
        Buffer buf = Buffer.buffer(payload);
        return (MqttPublishMessage) Proxy.newProxyInstance(
                MqttPublishMessage.class.getClassLoader(),
                new Class<?>[]{MqttPublishMessage.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "topicName" -> topic;
                    case "payload" -> buf;
                    case "qosLevel" -> MqttQoS.AT_MOST_ONCE;
                    case "isRetain" -> false;
                    case "messageId" -> 0;
                    default -> null;
                });
    }

    private static MqttSubscribeMessage fakeSubscribeMessage(String topicFilter, MqttQoS qos) {
        MqttTopicSubscription sub = (MqttTopicSubscription) Proxy.newProxyInstance(
                MqttTopicSubscription.class.getClassLoader(),
                new Class<?>[]{MqttTopicSubscription.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "topicName" -> topicFilter;
                    case "qualityOfService" -> qos;
                    default -> null;
                });
        return (MqttSubscribeMessage) Proxy.newProxyInstance(
                MqttSubscribeMessage.class.getClassLoader(),
                new Class<?>[]{MqttSubscribeMessage.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "topicSubscriptions" -> Collections.singletonList(sub);
                    case "messageId" -> 1;
                    default -> null;
                });
    }
}
