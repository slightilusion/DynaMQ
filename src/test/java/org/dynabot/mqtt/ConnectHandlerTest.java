package org.dynabot.mqtt;

import io.netty.handler.codec.mqtt.MqttConnectReturnCode;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import io.vertx.mqtt.MqttEndpoint;
import org.dynabot.auth.NoOpAuthProvider;
import org.dynabot.config.AppConfig;
import org.dynabot.mqtt.handler.ConnectHandler;
import org.dynabot.session.ClientSession;
import org.dynabot.session.LocalSessionManager;
import org.dynabot.subscription.SubscriptionManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.lang.reflect.Proxy;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(VertxExtension.class)
class ConnectHandlerTest {

    private ConnectHandler createHandler(Vertx vertx, int keepAliveMax) {
        JsonObject root = new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("mqtt", new JsonObject()
                                .put("keep-alive-max", keepAliveMax)));
        AppConfig config = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(root));
        return new ConnectHandler(
                vertx,
                new LocalSessionManager(),
                SubscriptionManager.create(vertx),
                config,
                new NoOpAuthProvider());
    }

    private static class StubEndpointState {
        final AtomicReference<MqttConnectReturnCode> rejectedCode = new AtomicReference<>();
        final AtomicBoolean accepted = new AtomicBoolean(false);
    }

    private MqttEndpoint createStubEndpoint(String clientId, int keepAliveSeconds, StubEndpointState state) {
        return createStubEndpoint(clientId, true, keepAliveSeconds, state);
    }

    private MqttEndpoint createStubEndpoint(String clientId, boolean cleanSession, int keepAliveSeconds,
            StubEndpointState state) {
        return (MqttEndpoint) Proxy.newProxyInstance(
                MqttEndpoint.class.getClassLoader(),
                new Class<?>[]{MqttEndpoint.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "clientIdentifier" -> clientId;
                    case "isCleanSession" -> cleanSession;
                    case "keepAliveTimeSeconds" -> keepAliveSeconds;
                    case "auth" -> null;
                    case "will" -> null;
                    case "isConnected" -> true;
                    case "reject" -> {
                        state.rejectedCode.set((MqttConnectReturnCode) args[0]);
                        yield proxy;
                    }
                    case "accept" -> {
                        state.accepted.set(true);
                        yield proxy;
                    }
                    default -> null;
                });
    }

    @Test
    void rejectsNegativeKeepAlive(Vertx vertx, VertxTestContext testContext) {
        ConnectHandler handler = createHandler(vertx, 300);
        StubEndpointState state = new StubEndpointState();
        MqttEndpoint endpoint = createStubEndpoint("client-neg", -1, state);

        handler.handle(endpoint, new ConcurrentHashMap<>())
                .onComplete(testContext.failing(err -> testContext.verify(() -> {
                    assertEquals(MqttConnectReturnCode.CONNECTION_REFUSED_SERVER_UNAVAILABLE, state.rejectedCode.get());
                    assertFalse(state.accepted.get());
                    testContext.completeNow();
                })));
    }

    @Test
    void rejectsZeroKeepAliveWhenKeepAliveMaxIsPositive(Vertx vertx, VertxTestContext testContext) {
        ConnectHandler handler = createHandler(vertx, 300);
        StubEndpointState state = new StubEndpointState();
        MqttEndpoint endpoint = createStubEndpoint("client-zero", 0, state);

        handler.handle(endpoint, new ConcurrentHashMap<>())
                .onComplete(testContext.failing(err -> testContext.verify(() -> {
                    assertEquals(MqttConnectReturnCode.CONNECTION_REFUSED_SERVER_UNAVAILABLE, state.rejectedCode.get());
                    assertFalse(state.accepted.get());
                    testContext.completeNow();
                })));
    }

    @Test
    void rejectsKeepAliveExceedingKeepAliveMax(Vertx vertx, VertxTestContext testContext) {
        ConnectHandler handler = createHandler(vertx, 300);
        StubEndpointState state = new StubEndpointState();
        MqttEndpoint endpoint = createStubEndpoint("client-high", 301, state);

        handler.handle(endpoint, new ConcurrentHashMap<>())
                .onComplete(testContext.failing(err -> testContext.verify(() -> {
                    assertEquals(MqttConnectReturnCode.CONNECTION_REFUSED_SERVER_UNAVAILABLE, state.rejectedCode.get());
                    assertFalse(state.accepted.get());
                    testContext.completeNow();
                })));
    }

    @Test
    void acceptsKeepAliveWithinKeepAliveMax(Vertx vertx, VertxTestContext testContext) {
        ConnectHandler handler = createHandler(vertx, 300);
        StubEndpointState state = new StubEndpointState();
        MqttEndpoint endpoint = createStubEndpoint("client-ok", 300, state);
        ConcurrentHashMap<String, ClientSession> localSessions = new ConcurrentHashMap<>();

        handler.handle(endpoint, localSessions)
                .onComplete(testContext.succeeding(session -> testContext.verify(() -> {
                    assertNull(state.rejectedCode.get());
                    assertTrue(state.accepted.get());
                    assertEquals(300, session.getKeepAliveSeconds());
                    assertTrue(localSessions.containsKey("client-ok"));
                    testContext.completeNow();
                })));
    }

    @Test
    void allowsZeroKeepAliveWhenKeepAliveMaxIsZero(Vertx vertx, VertxTestContext testContext) {
        ConnectHandler handler = createHandler(vertx, 0);
        StubEndpointState state = new StubEndpointState();
        MqttEndpoint endpoint = createStubEndpoint("client-zero-ok", 0, state);

        handler.handle(endpoint, new ConcurrentHashMap<>())
                .onComplete(testContext.succeeding(session -> testContext.verify(() -> {
                    assertNull(state.rejectedCode.get());
                    assertTrue(state.accepted.get());
                    assertEquals(0, session.getKeepAliveSeconds());
                    testContext.completeNow();
                })));
    }

    @Test
    void rejectsNullClientIdWhenCleanSessionIsFalse(Vertx vertx, VertxTestContext testContext) {
        ConnectHandler handler = createHandler(vertx, 300);
        StubEndpointState state = new StubEndpointState();
        MqttEndpoint endpoint = createStubEndpoint(null, false, 60, state);

        handler.handle(endpoint, new ConcurrentHashMap<>())
                .onComplete(testContext.failing(err -> testContext.verify(() -> {
                    assertEquals(MqttConnectReturnCode.CONNECTION_REFUSED_IDENTIFIER_REJECTED, state.rejectedCode.get());
                    assertFalse(state.accepted.get());
                    testContext.completeNow();
                })));
    }

    @Test
    void rejectsEmptyClientIdWhenCleanSessionIsFalse(Vertx vertx, VertxTestContext testContext) {
        ConnectHandler handler = createHandler(vertx, 300);
        StubEndpointState state = new StubEndpointState();
        MqttEndpoint endpoint = createStubEndpoint("", false, 60, state);

        handler.handle(endpoint, new ConcurrentHashMap<>())
                .onComplete(testContext.failing(err -> testContext.verify(() -> {
                    assertEquals(MqttConnectReturnCode.CONNECTION_REFUSED_IDENTIFIER_REJECTED, state.rejectedCode.get());
                    assertFalse(state.accepted.get());
                    testContext.completeNow();
                })));
    }

    @Test
    void autoGeneratesClientIdWhenEmptyAndCleanSessionIsTrue(Vertx vertx, VertxTestContext testContext) {
        ConnectHandler handler = createHandler(vertx, 300);
        StubEndpointState state = new StubEndpointState();
        MqttEndpoint endpoint = createStubEndpoint("", true, 60, state);
        ConcurrentHashMap<String, ClientSession> localSessions = new ConcurrentHashMap<>();

        handler.handle(endpoint, localSessions)
                .onComplete(testContext.succeeding(session -> testContext.verify(() -> {
                    assertNull(state.rejectedCode.get());
                    assertTrue(state.accepted.get());
                    assertNotNull(session.getClientId());
                    assertTrue(session.getClientId().startsWith("dynamq-"),
                            "Auto-generated ClientId should start with dynamq-: " + session.getClientId());
                    assertTrue(localSessions.containsKey(session.getClientId()));
                    testContext.completeNow();
                })));
    }
}
