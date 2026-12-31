package org.dynabot.mqtt;

import io.netty.handler.codec.mqtt.MqttConnectReturnCode;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import io.vertx.mqtt.MqttServer;
import org.dynabot.TestConfigs;
import org.dynabot.config.AppConfig;
import org.dynabot.mqtt.delivery.OutboundMessageDelivery;
import org.dynabot.mqtt.handler.DisconnectHandler;
import org.dynabot.mqtt.handler.PublishHandler;
import org.dynabot.session.ClientSession;
import org.dynabot.session.SessionManager;
import org.dynabot.subscription.SubscriptionManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(VertxExtension.class)
class MqttBrokerVerticleShutdownTest {

    @Test
    void stopClosesTcpSslAndWebSocketServers(Vertx vertx, VertxTestContext testContext) throws Throwable {
        AtomicBoolean tcpClosed = new AtomicBoolean(false);
        AtomicBoolean sslClosed = new AtomicBoolean(false);
        AtomicBoolean wsClosed = new AtomicBoolean(false);

        MqttBrokerVerticle verticle = new MqttBrokerVerticle();
        verticle.init(vertx, vertx.getOrCreateContext());
        verticle.setServersForTest(
                fakeServer(tcpClosed),
                fakeServer(sslClosed),
                fakeServer(wsClosed));

        Promise<Void> stopPromise = Promise.promise();
        verticle.stop(stopPromise);

        stopPromise.future().onComplete(testContext.succeeding(v -> testContext.verify(() -> {
            assertTrue(tcpClosed.get(), "MQTT TCP server must be closed on stop()");
            assertTrue(sslClosed.get(), "MQTT SSL server must be closed on stop()");
            assertTrue(wsClosed.get(), "MQTT WebSocket server must be closed on stop()");
            testContext.completeNow();
        })));

        assertTrue(testContext.awaitCompletion(5, TimeUnit.SECONDS));
    }

    @Test
    void stopClosesAllListenersBeforeClosingActiveEndpointsAndRejectsLateConnections(
            Vertx vertx, VertxTestContext testContext) throws Throwable {
        List<String> events = new CopyOnWriteArrayList<>();
        AppConfig config = configWithDrainTimeout(0L);

        TestMqttEndpoint activeEndpoint = new TestMqttEndpoint("client-active", true);
        ClientSession session = ClientSession.builder()
                .clientId("client-active")
                .cleanSession(true)
                .endpoint(activeEndpoint.endpoint())
                .build();

        MqttBrokerVerticle verticle = new MqttBrokerVerticle();
        verticle.init(vertx, vertx.getOrCreateContext());
        verticle.setAppConfigForTest(config);
        verticle.putLocalSessionForTest(session);

        Promise<Void> tcpCloseGate = Promise.promise();
        MqttServer tcpServer = recordingServer("tcp", events, tcpCloseGate.future());
        MqttServer sslServer = recordingServer("ssl", events, Future.succeededFuture());
        MqttServer wsServer = recordingServer("ws", events, Future.succeededFuture());
        MqttServer wssServer = recordingServer("wss", events, Future.succeededFuture());
        verticle.setServersForTest(tcpServer, sslServer, wsServer);
        verticle.addStartedServerForTest(wssServer);

        Promise<Void> stopPromise = Promise.promise();
        verticle.stop(stopPromise);

        // While TCP listener is still closing, active client endpoint must remain connected
        assertTrue(activeEndpoint.endpoint().isConnected(),
                "Active client endpoint must NOT be closed before listeners finish closing");
        assertTrue(verticle.isDraining(), "Verticle must enter draining state immediately on stop()");

        // Late connection arriving during drain must be rejected with SERVER_UNAVAILABLE
        TestMqttEndpoint lateEndpoint = new TestMqttEndpoint("late-client", true);
        verticle.handleEndpointForTest(lateEndpoint.endpoint());
        assertEquals(List.of(MqttConnectReturnCode.CONNECTION_REFUSED_SERVER_UNAVAILABLE),
                lateEndpoint.rejectedCodes,
                "Late connections during drain must be rejected with CONNECTION_REFUSED_SERVER_UNAVAILABLE");

        // Now allow TCP listener close to complete
        tcpCloseGate.complete();

        stopPromise.future().onComplete(testContext.succeeding(v -> testContext.verify(() -> {
            assertTrue(events.contains("tcp"));
            assertTrue(events.contains("ssl"));
            assertTrue(events.contains("ws"));
            assertTrue(events.contains("wss"));
            assertFalse(activeEndpoint.endpoint().isConnected(),
                    "Active client endpoint must be closed after listeners close");
            testContext.completeNow();
        })));

        assertTrue(testContext.awaitCompletion(5, TimeUnit.SECONDS));
    }

    @Test
    void stopWaitsForInflightQoS1PubackAndSuppressesQueueDrain(
            Vertx vertx, VertxTestContext testContext) throws Throwable {
        AppConfig config = configWithDrainTimeout(3000L);
        SessionManager sessionManager = SessionManager.create(vertx, config);
        OutboundMessageDelivery outboundDelivery = new OutboundMessageDelivery(sessionManager, config);

        TestMqttEndpoint endpoint = new TestMqttEndpoint("qos1-client", true);
        ClientSession session = ClientSession.builder()
                .clientId("qos1-client")
                .cleanSession(true)
                .endpoint(endpoint.endpoint())
                .build();
        session.getPendingQoS1().put(101, ClientSession.PendingMessage.builder()
                .messageId(101)
                .topic("sensors/temp")
                .payload("22.5".getBytes(StandardCharsets.UTF_8))
                .qos(1)
                .state(ClientSession.DeliveryState.WAIT_PUBACK)
                .sentAt(Instant.now())
                .build());
        // Queue another message that MUST NOT be promoted into inflight during draining
        session.getPendingQueue().add(ClientSession.QueuedMessage.builder()
                .topic("sensors/queued")
                .payload("queued".getBytes(StandardCharsets.UTF_8))
                .qos(1)
                .build());

        MqttBrokerVerticle verticle = new MqttBrokerVerticle();
        verticle.init(vertx, vertx.getOrCreateContext());
        verticle.setAppConfigForTest(config);
        verticle.setRuntimeDependenciesForTest(sessionManager, outboundDelivery, null, null, null);
        verticle.putLocalSessionForTest(session);

        Promise<Void> stopPromise = Promise.promise();
        verticle.stop(stopPromise);

        // Must still be waiting for PUBACK and endpoint must remain connected
        assertFalse(stopPromise.future().isComplete(), "stopPromise must wait for inflight QoS 1 PUBACK");
        assertTrue(endpoint.endpoint().isConnected(), "Endpoint must stay open while draining QoS 1");

        // Deliver PUBACK within drain window
        vertx.setTimer(50, id -> verticle.handlePubackForTest(endpoint.endpoint(), session, 101));

        stopPromise.future().onComplete(testContext.succeeding(v -> testContext.verify(() -> {
            assertTrue(session.getPendingQoS1().isEmpty(), "Pending QoS 1 message must be cleared on PUBACK");
            assertEquals(1, session.getPendingQueue().size(),
                    "Queued message must remain queued and NOT be drained into inflight during shutdown");
            assertTrue(endpoint.sentPublishes.isEmpty(),
                    "No new queued PUBLISH should be emitted during shutdown drain");
            assertFalse(endpoint.endpoint().isConnected(), "Endpoint must be closed after drain finishes");
            testContext.completeNow();
        })));

        assertTrue(testContext.awaitCompletion(5, TimeUnit.SECONDS));
    }

    @Test
    void stopWaitsForInflightOutboundAndInboundQoS2Handshakes(
            Vertx vertx, VertxTestContext testContext) throws Throwable {
        AppConfig config = configWithDrainTimeout(3000L);
        SessionManager sessionManager = SessionManager.create(vertx, config);
        OutboundMessageDelivery outboundDelivery = new OutboundMessageDelivery(sessionManager, config);

        TestMqttEndpoint endpoint = new TestMqttEndpoint("qos2-client", true);
        ClientSession session = ClientSession.builder()
                .clientId("qos2-client")
                .cleanSession(true)
                .endpoint(endpoint.endpoint())
                .build();
        session.getPendingQoS2().put(201, ClientSession.PendingMessage.builder()
                .messageId(201)
                .topic("orders/new")
                .payload("order-1".getBytes(StandardCharsets.UTF_8))
                .qos(2)
                .state(ClientSession.DeliveryState.WAIT_PUBREC)
                .sentAt(Instant.now())
                .build());
        session.addInboundQoS2(301);

        MqttBrokerVerticle verticle = new MqttBrokerVerticle();
        verticle.init(vertx, vertx.getOrCreateContext());
        verticle.setAppConfigForTest(config);
        verticle.setRuntimeDependenciesForTest(sessionManager, outboundDelivery, null, null, null);
        verticle.putLocalSessionForTest(session);

        Promise<Void> stopPromise = Promise.promise();
        verticle.stop(stopPromise);

        assertFalse(stopPromise.future().isComplete(), "stopPromise must wait for QoS 2 handshakes");

        // Step 1: Client sends PUBREC for outbound 201 -> broker sends PUBREL, still waiting
        vertx.setTimer(30, id -> {
            verticle.handlePubrecForTest(endpoint.endpoint(), session, 201);
            // Step 2: Client sends PUBREL for inbound 301 -> broker sends PUBCOMP, still waiting for outbound PUBCOMP
            vertx.setTimer(30, id2 -> {
                verticle.handlePubrelForTest(endpoint.endpoint(), session, 301);
                // Step 3: Client sends PUBCOMP for outbound 201 -> all QoS 2 complete!
                vertx.setTimer(30, id3 -> verticle.handlePubcompForTest(endpoint.endpoint(), session, 201));
            });
        });

        stopPromise.future().onComplete(testContext.succeeding(v -> testContext.verify(() -> {
            assertTrue(endpoint.sentPubrels.contains(201), "Broker must emit PUBREL for outbound QoS 2");
            assertTrue(endpoint.sentPubcomps.contains(301), "Broker must emit PUBCOMP for inbound QoS 2");
            assertTrue(session.getPendingQoS2().isEmpty(), "Outbound QoS 2 must be drained");
            assertTrue(session.getInboundQoS2().isEmpty(), "Inbound QoS 2 must be drained");
            assertFalse(endpoint.endpoint().isConnected(), "Endpoint must be closed after QoS 2 drain finishes");
            testContext.completeNow();
        })));

        assertTrue(testContext.awaitCompletion(5, TimeUnit.SECONDS));
    }

    @Test
    void stopCompletesPromptlyWhenStalledClientExceedsDrainTimeoutAndDoesNotPublishLwt(
            Vertx vertx, VertxTestContext testContext) throws Throwable {
        AppConfig config = configWithDrainTimeout(150L);
        SessionManager sessionManager = SessionManager.create(vertx, config);
        SubscriptionManager subscriptionManager = SubscriptionManager.create(vertx, config);
        OutboundMessageDelivery outboundDelivery = new OutboundMessageDelivery(sessionManager, config);

        AtomicBoolean lwtPublished = new AtomicBoolean(false);
        PublishHandler spyPublishHandler = new PublishHandler(
                sessionManager, subscriptionManager, null, null, null, outboundDelivery, null, null) {
            @Override
            public Future<Void> publishInternal(String sourceClientId, String topic,
                    io.vertx.core.buffer.Buffer payload, io.netty.handler.codec.mqtt.MqttQoS qos, boolean retain) {
                lwtPublished.set(true);
                return Future.succeededFuture();
            }
        };
        DisconnectHandler disconnectHandler = new DisconnectHandler(
                vertx, sessionManager, subscriptionManager, spyPublishHandler);

        TestMqttEndpoint stalledEndpoint = new TestMqttEndpoint("stalled-client", true);
        ClientSession session = ClientSession.builder()
                .clientId("stalled-client")
                .cleanSession(true)
                .endpoint(stalledEndpoint.endpoint())
                .willMessage(ClientSession.WillMessage.builder()
                        .topic("clients/stalled/status")
                        .payload("offline".getBytes(StandardCharsets.UTF_8))
                        .qos(1)
                        .retain(false)
                        .build())
                .build();
        session.getPendingQoS1().put(401, ClientSession.PendingMessage.builder()
                .messageId(401)
                .topic("alerts/1")
                .payload("ping".getBytes(StandardCharsets.UTF_8))
                .qos(1)
                .state(ClientSession.DeliveryState.WAIT_PUBACK)
                .sentAt(Instant.now())
                .build());

        MqttBrokerVerticle verticle = new MqttBrokerVerticle();
        verticle.init(vertx, vertx.getOrCreateContext());
        verticle.setAppConfigForTest(config);
        verticle.setRuntimeDependenciesForTest(
                sessionManager, outboundDelivery, null, spyPublishHandler, disconnectHandler);
        verticle.putLocalSessionForTest(session);

        long startMs = System.currentTimeMillis();
        Promise<Void> stopPromise = Promise.promise();
        verticle.stop(stopPromise);

        stopPromise.future().onComplete(testContext.succeeding(v -> testContext.verify(() -> {
            long elapsedMs = System.currentTimeMillis() - startMs;
            assertTrue(elapsedMs >= 100L, "stop() must wait for drain-timeout-ms when a client is stalled");
            assertTrue(elapsedMs < 2000L, "stop() must complete promptly after drain-timeout-ms expires");
            assertFalse(stalledEndpoint.endpoint().isConnected(),
                    "Stalled endpoint must be closed once drain-timeout-ms expires");
            assertNull(session.getWillMessage(), "Will message must be cleared on planned shutdown");
            assertFalse(lwtPublished.get(), "Planned shutdown must NOT publish Last Will and Testament");
            testContext.completeNow();
        })));

        assertTrue(testContext.awaitCompletion(5, TimeUnit.SECONDS));
    }

    private AppConfig configWithDrainTimeout(long drainTimeoutMs) {
        JsonObject raw = TestConfigs.withTestSecurity(new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("server", new JsonObject()
                                .put("readiness-drain-delay-ms", 0L)
                                .put("drain-timeout-ms", drainTimeoutMs)
                                .put("shutdown-timeout-ms", Math.max(1000L, drainTimeoutMs + 1000L)))
                        .put("redis", new JsonObject().put("enabled", false))
                        .put("kafka", new JsonObject().put("enabled", false))));
        return new AppConfig(raw);
    }

    private MqttServer fakeServer(AtomicBoolean closedFlag) {
        return (MqttServer) Proxy.newProxyInstance(
                MqttServer.class.getClassLoader(),
                new Class<?>[] { MqttServer.class },
                (proxy, method, args) -> {
                    if ("close".equals(method.getName())) {
                        closedFlag.set(true);
                        return Future.succeededFuture();
                    }
                    return null;
                });
    }

    private MqttServer recordingServer(String name, List<String> events, Future<Void> closeResult) {
        return (MqttServer) Proxy.newProxyInstance(
                MqttServer.class.getClassLoader(),
                new Class<?>[] { MqttServer.class },
                (proxy, method, args) -> {
                    if ("close".equals(method.getName())) {
                        events.add(name);
                        return closeResult;
                    }
                    return null;
                });
    }
}
