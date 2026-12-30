package org.dynabot.mqtt.handler;

import io.netty.handler.codec.mqtt.MqttConnectReturnCode;
import io.netty.handler.codec.mqtt.MqttProperties;
import io.netty.handler.codec.mqtt.MqttQoS;
import io.vertx.core.DeploymentOptions;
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
import io.vertx.mqtt.messages.MqttUnsubscribeMessage;
import org.dynabot.acl.AclProvider;
import org.dynabot.acl.NoOpAclProvider;
import org.dynabot.acl.SimpleAclProvider;
import org.dynabot.auth.AuthProvider;
import org.dynabot.auth.NoOpAuthProvider;
import org.dynabot.auth.SimpleAuthProvider;
import org.dynabot.config.AppConfig;
import org.dynabot.mqtt.MqttBrokerVerticle;
import org.dynabot.retain.LocalRetainMessageStore;
import org.dynabot.session.ClientSession;
import org.dynabot.session.LocalSessionManager;
import org.dynabot.subscription.SubscriptionManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.lang.reflect.Proxy;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(VertxExtension.class)
class MqttHandlersTest {

    @Test
    void connectHandlerAcceptsValidClientAndCapturesWill(Vertx vertx, VertxTestContext testContext) {
        AppConfig config = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(new JsonObject()));
        LocalSessionManager sessionManager = new LocalSessionManager();
        SubscriptionManager subscriptionManager = SubscriptionManager.create(vertx);
        ConnectHandler handler = new ConnectHandler(vertx, sessionManager, subscriptionManager, config, new NoOpAuthProvider());

        EndpointRecorder recorder = new EndpointRecorder("sensor-1", true, null,
                new MqttWill(true, "status/sensor-1", Buffer.buffer("offline"), 1, true, MqttProperties.NO_PROPERTIES));
        ConcurrentHashMap<String, ClientSession> localSessions = new ConcurrentHashMap<>();

        handler.handle(recorder.endpoint, localSessions)
                .onComplete(testContext.succeeding(session -> testContext.verify(() -> {
                    assertTrue(recorder.accepted.get());
                    assertFalse(recorder.sessionPresent.get());
                    assertEquals("sensor-1", session.getClientId());
                    assertNotNull(session.getWillMessage());
                    assertEquals("status/sensor-1", session.getWillMessage().getTopic());
                    assertTrue(localSessions.containsKey("sensor-1"));
                    testContext.completeNow();
                })));
    }

    @Test
    void connectHandlerGeneratesClientIdAndRejectsInvalidAuth(Vertx vertx, VertxTestContext testContext) {
        String aliceHash = new org.dynabot.auth.PasswordHasher(4).hash("pass");
        JsonObject raw = new JsonObject().put("dynamq", new JsonObject()
                .put("auth", new JsonObject()
                        .put("enabled", true)
                        .put("bcrypt-cost", 4)
                        .put("simple", new JsonObject()
                                .put("users", new JsonArray()
                                        .add(new JsonObject().put("username", "alice").put("password-hash", aliceHash))))));
        AppConfig config = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(raw));
        AuthProvider authProvider = new SimpleAuthProvider(config);
        LocalSessionManager sessionManager = new LocalSessionManager();
        SubscriptionManager subscriptionManager = SubscriptionManager.create(vertx);
        ConnectHandler handler = new ConnectHandler(vertx, sessionManager, subscriptionManager, config, authProvider);

        EndpointRecorder badRecorder = new EndpointRecorder("", true, new MqttAuth("alice", "wrong"), null);
        ConcurrentHashMap<String, ClientSession> localSessions = new ConcurrentHashMap<>();

        handler.handle(badRecorder.endpoint, localSessions)
                .onComplete(testContext.failing(err -> testContext.verify(() -> {
                    assertEquals(MqttConnectReturnCode.CONNECTION_REFUSED_BAD_USER_NAME_OR_PASSWORD,
                            badRecorder.rejectedCode.get());
                    assertTrue(localSessions.isEmpty());
                    testContext.completeNow();
                })));
    }

    @Test
    void subscribeHandlerGrantsValidRejectsInvalidAndDeliversRetained(Vertx vertx, VertxTestContext testContext) {
        JsonObject raw = new JsonObject().put("dynamq", new JsonObject()
                .put("acl", new JsonObject()
                        .put("enabled", true)
                        .put("default-allow", true)
                        .put("rules", new JsonArray()
                                .add(new JsonObject()
                                        .put("id", "deny-admin")
                                        .put("action", "subscribe")
                                        .put("topic", "admin/#")
                                        .put("allow", false)
                                        .put("priority", 10)))));
        AppConfig config = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(raw));
        LocalSessionManager sessionManager = new LocalSessionManager();
        SubscriptionManager subscriptionManager = SubscriptionManager.create(vertx);
        LocalRetainMessageStore retainStore = new LocalRetainMessageStore();
        retainStore.store("sensors/room1/temp", Buffer.buffer("23.5"), 1);

        SubscribeHandler handler = new SubscribeHandler(
                vertx, sessionManager, subscriptionManager, retainStore, new SimpleAclProvider(config));

        EndpointRecorder recorder = new EndpointRecorder("sub-1", true, null, null);
        ClientSession session = sessionManager.createSession("sub-1", true).result();
        session.setEndpoint(recorder.endpoint);

        MqttSubscribeMessage subMsg = createSubscribeMessage(42, List.of(
                createTopicSub("sensors/+/temp", MqttQoS.AT_LEAST_ONCE),
                createTopicSub("invalid/#/topic", MqttQoS.AT_MOST_ONCE),
                createTopicSub("admin/secret", MqttQoS.AT_MOST_ONCE)
        ));

        handler.handle(recorder.endpoint, session, subMsg)
                .compose(v -> {
                    MqttUnsubscribeMessage unsubMsg = createUnsubscribeMessage(43, List.of("sensors/+/temp"));
                    return handler.handleUnsubscribe(recorder.endpoint, session, unsubMsg);
                })
                .onComplete(testContext.succeeding(v -> testContext.verify(() -> {
                    assertEquals(42, recorder.subAckMessageId.get());
                    assertEquals(List.of(MqttQoS.AT_LEAST_ONCE, MqttQoS.FAILURE, MqttQoS.FAILURE),
                            recorder.grantedQos);
                    assertEquals(1, recorder.publishedTopics.size());
                    assertEquals("sensors/room1/temp", recorder.publishedTopics.get(0));
                    assertEquals(43, recorder.unsubAckMessageId.get());
                    assertTrue(session.getSubscriptions().isEmpty());
                    testContext.completeNow();
                })));
    }

    @Test
    void publishHandlerAcksRoutesAndManagesRetainedMessages(Vertx vertx, VertxTestContext testContext) {
        JsonObject raw = new JsonObject().put("dynamq", new JsonObject()
                .put("kafka", new JsonObject().put("enabled", false)));
        AppConfig config = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(raw));
        LocalSessionManager sessionManager = new LocalSessionManager();
        SubscriptionManager subscriptionManager = SubscriptionManager.create(vertx);
        LocalRetainMessageStore retainStore = new LocalRetainMessageStore();

        PublishHandler handler = new PublishHandler(
                vertx, sessionManager, subscriptionManager, config, retainStore, null, new NoOpAclProvider(), null);

        EndpointRecorder pubRecorder = new EndpointRecorder("pub-1", true, null, null);
        ClientSession pubSession = sessionManager.createSession("pub-1", true).result();
        pubSession.setEndpoint(pubRecorder.endpoint);

        EndpointRecorder subRecorder = new EndpointRecorder("sub-2", true, null, null);
        ClientSession subSession = sessionManager.createSession("sub-2", true).result();
        subSession.setEndpoint(subRecorder.endpoint);
        subscriptionManager.addSubscription("sub-2", "telemetry/#", 1);

        MqttPublishMessage qos1Retain = createPublishMessage(7, "telemetry/dev1", Buffer.buffer("hello"), MqttQoS.AT_LEAST_ONCE, true);
        MqttPublishMessage qos2Clear = createPublishMessage(8, "telemetry/dev1", Buffer.buffer(), MqttQoS.EXACTLY_ONCE, true);

        handler.handle(pubRecorder.endpoint, pubSession, qos1Retain)
                .compose(v -> {
                    assertEquals(1, retainStore.getRetainCount());
                    return handler.handle(pubRecorder.endpoint, pubSession, qos2Clear);
                })
                .onComplete(testContext.succeeding(v -> testContext.verify(() -> {
                    assertEquals(7, pubRecorder.pubAckMessageId.get());
                    assertEquals(8, pubRecorder.pubRecMessageId.get());
                    assertEquals(0, retainStore.getRetainCount());
                    assertFalse(subRecorder.publishedTopics.isEmpty());
                    assertEquals("telemetry/dev1", subRecorder.publishedTopics.get(0));
                    testContext.completeNow();
                })));
    }

    @Test
    void disconnectHandlerCleansCleanSessionRetainsPersistentAndPublishesWill(Vertx vertx, VertxTestContext testContext) {
        LocalSessionManager sessionManager = new LocalSessionManager();
        SubscriptionManager subscriptionManager = SubscriptionManager.create(vertx);
        DisconnectHandler handler = new DisconnectHandler(vertx, sessionManager, subscriptionManager);

        AtomicReference<JsonObject> receivedWill = new AtomicReference<>();
        vertx.eventBus().<JsonObject>consumer("mqtt.will.publish", msg -> receivedWill.set(msg.body()));

        EndpointRecorder cleanRec = new EndpointRecorder("clean-client", true, null, null);
        ClientSession cleanSession = sessionManager.createSession("clean-client", true).result();
        cleanSession.setEndpoint(cleanRec.endpoint);
        cleanSession.setWillMessage(ClientSession.WillMessage.builder()
                .topic("devices/clean-client/status")
                .payload("lost".getBytes(StandardCharsets.UTF_8))
                .qos(1)
                .retain(true)
                .build());
        subscriptionManager.addSubscription("clean-client", "devices/#", 1);

        EndpointRecorder persistRec = new EndpointRecorder("persist-client", false, null, null);
        ClientSession persistSession = sessionManager.createSession("persist-client", false).result();
        persistSession.setEndpoint(persistRec.endpoint);

        handler.handle(cleanRec.endpoint, cleanSession, true)
                .compose(v -> handler.handle(persistRec.endpoint, persistSession, false))
                .onComplete(testContext.succeeding(v -> vertx.setTimer(50, id -> testContext.verify(() -> {
                    assertTrue(sessionManager.getSession("clean-client").result().isEmpty());
                    assertTrue(subscriptionManager.getClientSubscriptions("clean-client").isEmpty());
                    assertTrue(sessionManager.getSession("persist-client").result().isPresent());
                    assertNull(sessionManager.getSession("persist-client").result().get().getEndpoint());
                    assertNotNull(receivedWill.get());
                    assertEquals("devices/clean-client/status", receivedWill.get().getString("topic"));
                    testContext.completeNow();
                }))));
    }

    @Test
    void mqttBrokerVerticleEndToEndConnectSubscribePublish(Vertx vertx, VertxTestContext testContext) throws Exception {
        int mqttPort = findFreePort();
        JsonObject config = new JsonObject().put("dynamq", new JsonObject()
                .put("server", new JsonObject().put("port", mqttPort))
                .put("redis", new JsonObject().put("enabled", false))
                .put("kafka", new JsonObject().put("enabled", false))
                .put("cluster", new JsonObject().put("enabled", false))
                .put("auth", new JsonObject().put("enabled", false))
                .put("acl", new JsonObject().put("enabled", false)));

        vertx.deployVerticle(new MqttBrokerVerticle(), new DeploymentOptions().setConfig(org.dynabot.TestConfigs.withTestSecurity(config)))
                .onComplete(testContext.succeeding(deploymentId -> {
                    MqttClient subscriber = MqttClient.create(vertx, new MqttClientOptions().setClientId("it-sub"));
                    MqttClient publisher = MqttClient.create(vertx, new MqttClientOptions().setClientId("it-pub"));

                    subscriber.publishHandler(msg -> testContext.verify(() -> {
                        assertEquals("iot/sensors/temp", msg.topicName());
                        assertEquals("25.4", msg.payload().toString());
                        publisher.disconnect();
                        subscriber.disconnect();
                        testContext.completeNow();
                    }));

                    subscriber.connect(mqttPort, "127.0.0.1")
                            .compose(ack -> subscriber.subscribe("iot/+/temp", 1))
                            .compose(subId -> publisher.connect(mqttPort, "127.0.0.1"))
                            .compose(ack -> publisher.publish("iot/sensors/temp", Buffer.buffer("25.4"),
                                    MqttQoS.AT_LEAST_ONCE, false, false))
                            .onFailure(testContext::failNow);
                }));
    }

    private static int findFreePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static MqttTopicSubscription createTopicSub(String topic, MqttQoS qos) {
        return (MqttTopicSubscription) Proxy.newProxyInstance(
                MqttTopicSubscription.class.getClassLoader(),
                new Class<?>[]{MqttTopicSubscription.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "topicName" -> topic;
                    case "qualityOfService" -> qos;
                    default -> null;
                });
    }

    private static MqttSubscribeMessage createSubscribeMessage(int messageId, List<MqttTopicSubscription> subs) {
        return (MqttSubscribeMessage) Proxy.newProxyInstance(
                MqttSubscribeMessage.class.getClassLoader(),
                new Class<?>[]{MqttSubscribeMessage.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "messageId" -> messageId;
                    case "topicSubscriptions" -> subs;
                    default -> null;
                });
    }

    private static MqttUnsubscribeMessage createUnsubscribeMessage(int messageId, List<String> topics) {
        return (MqttUnsubscribeMessage) Proxy.newProxyInstance(
                MqttUnsubscribeMessage.class.getClassLoader(),
                new Class<?>[]{MqttUnsubscribeMessage.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "messageId" -> messageId;
                    case "topics" -> topics;
                    default -> null;
                });
    }

    private static MqttPublishMessage createPublishMessage(int messageId, String topic, Buffer payload,
                                                           MqttQoS qos, boolean retain) {
        return (MqttPublishMessage) Proxy.newProxyInstance(
                MqttPublishMessage.class.getClassLoader(),
                new Class<?>[]{MqttPublishMessage.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "messageId" -> messageId;
                    case "topicName" -> topic;
                    case "payload" -> payload;
                    case "qosLevel" -> qos;
                    case "isRetain" -> retain;
                    case "isDup" -> false;
                    default -> null;
                });
    }

    private static class EndpointRecorder {
        final AtomicBoolean accepted = new AtomicBoolean(false);
        final AtomicBoolean sessionPresent = new AtomicBoolean(false);
        final AtomicReference<MqttConnectReturnCode> rejectedCode = new AtomicReference<>();
        final AtomicInteger subAckMessageId = new AtomicInteger(-1);
        final List<MqttQoS> grantedQos = new ArrayList<>();
        final AtomicInteger unsubAckMessageId = new AtomicInteger(-1);
        final AtomicInteger pubAckMessageId = new AtomicInteger(-1);
        final AtomicInteger pubRecMessageId = new AtomicInteger(-1);
        final List<String> publishedTopics = new ArrayList<>();
        final MqttEndpoint endpoint;

        @SuppressWarnings("unchecked")
        EndpointRecorder(String clientId, boolean cleanSession, MqttAuth auth, MqttWill will) {
            this.endpoint = (MqttEndpoint) Proxy.newProxyInstance(
                    MqttEndpoint.class.getClassLoader(),
                    new Class<?>[]{MqttEndpoint.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "clientIdentifier" -> clientId;
                        case "isCleanSession" -> cleanSession;
                        case "keepAliveTimeSeconds" -> 60;
                        case "auth" -> auth;
                        case "will" -> will;
                        case "isConnected" -> true;
                        case "accept" -> {
                            accepted.set(true);
                            if (args != null && args.length > 0 && args[0] instanceof Boolean b) {
                                sessionPresent.set(b);
                            }
                            yield proxy;
                        }
                        case "reject" -> {
                            if (args != null && args.length > 0 && args[0] instanceof MqttConnectReturnCode code) {
                                rejectedCode.set(code);
                            }
                            yield proxy;
                        }
                        case "subscribeAcknowledge" -> {
                            subAckMessageId.set((Integer) args[0]);
                            grantedQos.clear();
                            grantedQos.addAll((List<MqttQoS>) args[1]);
                            yield proxy;
                        }
                        case "unsubscribeAcknowledge" -> {
                            unsubAckMessageId.set((Integer) args[0]);
                            yield proxy;
                        }
                        case "publishAcknowledge" -> {
                            pubAckMessageId.set((Integer) args[0]);
                            yield proxy;
                        }
                        case "publishReceived" -> {
                            pubRecMessageId.set((Integer) args[0]);
                            yield proxy;
                        }
                        case "publish" -> {
                            publishedTopics.add((String) args[0]);
                            yield io.vertx.core.Future.succeededFuture(1);
                        }
                        case "close" -> null;
                        default -> null;
                    });
        }
    }
}
