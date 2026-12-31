package org.dynabot.mqtt.handler;

import io.netty.handler.codec.mqtt.MqttQoS;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;
import io.vertx.mqtt.MqttEndpoint;
import io.vertx.mqtt.MqttTopicSubscription;
import io.vertx.mqtt.messages.MqttPublishMessage;
import io.vertx.mqtt.messages.MqttSubscribeMessage;
import org.dynabot.acl.AclProvider;
import org.dynabot.acl.AclRule;
import org.dynabot.config.AppConfig;
import org.dynabot.retain.LocalRetainMessageStore;
import org.dynabot.session.ClientSession;
import org.dynabot.session.LocalSessionManager;
import org.dynabot.subscription.SubscriptionManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for MQTT 3.1.1 topic validation in PublishHandler and SubscribeHandler.
 */
class HandlerTopicValidationTest {

    private Vertx vertx;
    private LocalSessionManager sessionManager;
    private SubscriptionManager subscriptionManager;
    private LocalRetainMessageStore retainStore;
    private AppConfig appConfig;

    @BeforeEach
    void setUp() {
        vertx = Vertx.vertx();
        sessionManager = new LocalSessionManager();
        subscriptionManager = SubscriptionManager.create(vertx);
        retainStore = new LocalRetainMessageStore();
        appConfig = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("kafka", new JsonObject().put("enabled", false)))));
    }

    @AfterEach
    void tearDown() {
        if (vertx != null) {
            vertx.close();
        }
    }

    @Test
    void testPublishHandlerRejectsInvalidTopicsAndSkipsProcessing() {
        String[] invalidTopics = {
                null,
                "",
                "sensors/+/temp",
                "sensors/#",
                "#",
                "+",
                "sensors/room\u0000/temp",
                "\u0000"
        };

        for (String invalidTopic : invalidTopics) {
            AtomicInteger aclCalls = new AtomicInteger();
            AclProvider spyAcl = createAclProvider(aclCalls, true);
            PublishHandler handler = new PublishHandler(
                    vertx, sessionManager, subscriptionManager, appConfig,
                    retainStore, null, spyAcl, null);

            EndpointRecorder recorder = new EndpointRecorder();
            MqttEndpoint endpoint = recorder.asProxy();
            ClientSession session = ClientSession.builder()
                    .clientId("pub-client")
                    .username("user1")
                    .endpoint(endpoint)
                    .build();

            // Subscribe a local listener to ensure nothing is routed
            subscriptionManager.addSubscription("sub-client", "#", 1);

            MqttPublishMessage message = createPublishMessage(
                    invalidTopic, Buffer.buffer("hello"), MqttQoS.AT_LEAST_ONCE, true, 42);

            Future<Void> result = handler.handle(endpoint, session, message);
            assertTrue(result.succeeded(), "Expected succeeded future for topic: " + invalidTopic);
            assertTrue(recorder.closed.get(), "Expected endpoint.close() for invalid topic: " + invalidTopic);
            assertEquals(0, aclCalls.get(), "ACL check must be skipped for invalid topic: " + invalidTopic);
            assertEquals(0, recorder.pubAckCount.get(), "PUBACK must be skipped for invalid topic: " + invalidTopic);
            assertEquals(0, recorder.pubRecCount.get(), "PUBREC must be skipped for invalid topic: " + invalidTopic);
            assertEquals(0, retainStore.getRetainCount(), "Retain must be skipped for invalid topic: " + invalidTopic);
        }
    }

    @Test
    void testPublishHandlerProcessesValidTopicNormally() {
        AtomicInteger aclCalls = new AtomicInteger();
        AclProvider spyAcl = createAclProvider(aclCalls, true);
        PublishHandler handler = new PublishHandler(
                vertx, sessionManager, subscriptionManager, appConfig,
                retainStore, null, spyAcl, null);

        EndpointRecorder pubRecorder = new EndpointRecorder();
        MqttEndpoint pubEndpoint = pubRecorder.asProxy();
        ClientSession pubSession = ClientSession.builder()
                .clientId("pub-client")
                .username("user1")
                .endpoint(pubEndpoint)
                .build();

        MqttPublishMessage message = createPublishMessage(
                "sensors/room1/temp", Buffer.buffer("22.5"), MqttQoS.AT_LEAST_ONCE, true, 7);

        Future<Void> result = handler.handle(pubEndpoint, pubSession, message);
        assertTrue(result.succeeded());
        assertFalse(pubRecorder.closed.get());
        assertEquals(1, aclCalls.get());
        assertEquals(1, pubRecorder.pubAckCount.get());
        assertEquals(1, retainStore.getRetainCount());
    }

    @Test
    void testSubscribeHandlerRejectsNullBytesAndInvalidFilters() {
        AtomicInteger aclCalls = new AtomicInteger();
        AclProvider spyAcl = createAclProvider(aclCalls, true);
        SubscribeHandler handler = new SubscribeHandler(
                vertx, sessionManager, subscriptionManager, retainStore, spyAcl);

        assertFalse(handler.isValidTopicFilter(null));
        assertFalse(handler.isValidTopicFilter(""));
        assertFalse(handler.isValidTopicFilter("sensors/\u0000/temp"));
        assertFalse(handler.isValidTopicFilter("\u0000"));
        assertFalse(handler.isValidTopicFilter("a/#/b"));
        assertFalse(handler.isValidTopicFilter("a/b#"));
        assertFalse(handler.isValidTopicFilter("a/b+"));

        assertTrue(handler.isValidTopicFilter("sensors/+/temp"));
        assertTrue(handler.isValidTopicFilter("sensors/#"));
        assertTrue(handler.isValidTopicFilter("$SYS/#"));
        assertTrue(handler.isValidTopicFilter("/"));

        EndpointRecorder recorder = new EndpointRecorder();
        MqttEndpoint endpoint = recorder.asProxy();
        ClientSession session = ClientSession.builder()
                .clientId("sub-client")
                .username("user1")
                .endpoint(endpoint)
                .build();

        List<MqttTopicSubscription> subs = List.of(
                createTopicSubscription("sensors/bad\u0000/temp", MqttQoS.AT_LEAST_ONCE),
                createTopicSubscription("sensors/+/temp", MqttQoS.AT_LEAST_ONCE),
                createTopicSubscription("a/#/b", MqttQoS.AT_MOST_ONCE)
        );
        MqttSubscribeMessage subscribeMessage = createSubscribeMessage(99, subs);

        Future<Void> result = handler.handle(endpoint, session, subscribeMessage);
        assertTrue(result.succeeded());
        assertEquals(List.of(MqttQoS.FAILURE, MqttQoS.AT_LEAST_ONCE, MqttQoS.FAILURE),
                recorder.lastGrantedQos.get());
        assertEquals(1, aclCalls.get(), "Only the single valid filter should reach ACL");
        assertTrue(subscriptionManager.getClientSubscriptions("sub-client").contains("sensors/+/temp"));
        assertEquals(1, subscriptionManager.getClientSubscriptions("sub-client").size());
    }

    @Test
    void testDisconnectHandlerDropsInvalidWillTopicsWithoutCallingPublishInternal() {
        String[] invalidTopics = {
                null,
                "",
                "devices/+/status",
                "devices/#",
                "devices/bad\u0000/status"
        };

        for (int i = 0; i < invalidTopics.length; i++) {
            String invalidTopic = invalidTopics[i];
            AtomicInteger publishInternalCalls = new AtomicInteger(0);
            PublishHandler spyPublishHandler = new PublishHandler(
                    vertx, sessionManager, subscriptionManager, appConfig,
                    retainStore, null, createAclProvider(new AtomicInteger(), true), null) {
                @Override
                public Future<Void> publishInternal(String sourceClientId, String topic, Buffer payload,
                        MqttQoS qos, boolean retain) {
                    publishInternalCalls.incrementAndGet();
                    return super.publishInternal(sourceClientId, topic, payload, qos, retain);
                }
            };

            DisconnectHandler disconnectHandler = new DisconnectHandler(
                    vertx, sessionManager, subscriptionManager, spyPublishHandler);

            String clientId = "restored-bad-will-" + i;
            EndpointRecorder recorder = new EndpointRecorder();
            MqttEndpoint endpoint = recorder.asProxy();
            ClientSession session = sessionManager.createSession(clientId, false).result();
            session.setEndpoint(endpoint);
            session.setRestored(true);
            session.setWillMessage(ClientSession.WillMessage.builder()
                    .topic(invalidTopic)
                    .payload("offline".getBytes(java.nio.charset.StandardCharsets.UTF_8))
                    .qos(1)
                    .retain(true)
                    .build());

            Future<Void> result = disconnectHandler.handle(endpoint, session, true);
            assertTrue(result.succeeded(), "Disconnect should succeed cleanly for invalid Will topic: " + invalidTopic);
            assertEquals(0, publishInternalCalls.get(),
                    "publishInternal() must be skipped for invalid Will topic: " + invalidTopic);
            assertEquals(0, retainStore.getRetainCount(),
                    "Retain store must remain empty for invalid Will topic: " + invalidTopic);
        }
    }

    private static AclProvider createAclProvider(AtomicInteger callCounter, boolean allow) {
        return new AclProvider() {
            @Override
            public Future<Boolean> checkPermission(String clientId, String username, String action, String topic) {
                callCounter.incrementAndGet();
                return Future.succeededFuture(allow);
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
    }

    private static MqttPublishMessage createPublishMessage(
            String topic, Buffer payload, MqttQoS qos, boolean retain, int messageId) {
        return (MqttPublishMessage) Proxy.newProxyInstance(
                MqttPublishMessage.class.getClassLoader(),
                new Class<?>[]{MqttPublishMessage.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "topicName" -> topic;
                    case "payload" -> payload;
                    case "qosLevel" -> qos;
                    case "isRetain" -> retain;
                    case "messageId" -> messageId;
                    default -> defaultReturnValue(method.getReturnType());
                });
    }

    private static MqttTopicSubscription createTopicSubscription(String topicFilter, MqttQoS qos) {
        return (MqttTopicSubscription) Proxy.newProxyInstance(
                MqttTopicSubscription.class.getClassLoader(),
                new Class<?>[]{MqttTopicSubscription.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "topicName" -> topicFilter;
                    case "qualityOfService" -> qos;
                    default -> defaultReturnValue(method.getReturnType());
                });
    }

    private static MqttSubscribeMessage createSubscribeMessage(int messageId, List<MqttTopicSubscription> subs) {
        return (MqttSubscribeMessage) Proxy.newProxyInstance(
                MqttSubscribeMessage.class.getClassLoader(),
                new Class<?>[]{MqttSubscribeMessage.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "messageId" -> messageId;
                    case "topicSubscriptions" -> subs;
                    default -> defaultReturnValue(method.getReturnType());
                });
    }

    private static Object defaultReturnValue(Class<?> returnType) {
        if (returnType == boolean.class) return false;
        if (returnType == int.class) return 0;
        if (returnType == long.class) return 0L;
        return null;
    }

    private static class EndpointRecorder {
        final AtomicBoolean closed = new AtomicBoolean(false);
        final AtomicInteger pubAckCount = new AtomicInteger(0);
        final AtomicInteger pubRecCount = new AtomicInteger(0);
        final AtomicReference<List<MqttQoS>> lastGrantedQos = new AtomicReference<>();

        @SuppressWarnings("unchecked")
        MqttEndpoint asProxy() {
            return (MqttEndpoint) Proxy.newProxyInstance(
                    MqttEndpoint.class.getClassLoader(),
                    new Class<?>[]{MqttEndpoint.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "close" -> {
                            closed.set(true);
                            yield null;
                        }
                        case "isConnected" -> !closed.get();
                        case "publishAcknowledge" -> {
                            pubAckCount.incrementAndGet();
                            yield proxy;
                        }
                        case "publishReceived" -> {
                            pubRecCount.incrementAndGet();
                            yield proxy;
                        }
                        case "subscribeAcknowledge" -> {
                            if (args != null && args.length >= 2 && args[1] instanceof List<?> list) {
                                lastGrantedQos.set(new ArrayList<>((List<MqttQoS>) list));
                            }
                            yield proxy;
                        }
                        default -> defaultReturnValue(method.getReturnType());
                    });
        }
    }
}
