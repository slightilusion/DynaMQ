package org.dynabot.mqtt.delivery;

import io.netty.handler.codec.mqtt.MqttQoS;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import io.vertx.mqtt.MqttEndpoint;
import org.dynabot.TestConfigs;
import org.dynabot.cluster.ClusterMessageRouter;
import org.dynabot.config.AppConfig;
import org.dynabot.metrics.MetricsVerticle;
import org.dynabot.session.ClientSession;
import org.dynabot.session.LocalSessionManager;
import org.dynabot.subscription.SubscriptionManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(VertxExtension.class)
class OutboundBackpressureTest {

    @BeforeEach
    void setUp() {
        MetricsVerticle.resetInMemoryMetrics();
    }

    private AppConfig buildConfig(int maxInflight, int maxQueue, int highWaterMark, int disconnectThreshold) {
        JsonObject root = new JsonObject().put("dynamq", new JsonObject()
                .put("cluster", new JsonObject().put("enabled", false).put("node-name", "node-1"))
                .put("redis", new JsonObject().put("enabled", false))
                .put("kafka", new JsonObject().put("enabled", false))
                .put("mqtt", new JsonObject()
                        .put("max-inflight-messages", maxInflight)
                        .put("max-queued-messages", maxQueue)
                        .put("outbound-write-queue-high-water-mark", highWaterMark)
                        .put("backpressure-disconnect-threshold", disconnectThreshold)));
        return new AppConfig(TestConfigs.withTestSecurity(root));
    }

    private static class SlowEndpointHarness {
        final List<Promise<Integer>> pendingWritePromises = new ArrayList<>();
        final List<String> publishedTopics = new ArrayList<>();
        final AtomicBoolean connected = new AtomicBoolean(true);
        final AtomicInteger closeCalls = new AtomicInteger(0);
        final boolean autoCompleteWrites;
        final MqttEndpoint endpoint;

        SlowEndpointHarness(String clientId, boolean autoCompleteWrites) {
            this.autoCompleteWrites = autoCompleteWrites;
            this.endpoint = (MqttEndpoint) Proxy.newProxyInstance(
                    MqttEndpoint.class.getClassLoader(),
                    new Class<?>[]{MqttEndpoint.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "clientIdentifier" -> clientId;
                        case "isConnected" -> connected.get();
                        case "close" -> {
                            connected.set(false);
                            closeCalls.incrementAndGet();
                            yield proxy;
                        }
                        case "publish" -> {
                            publishedTopics.add((String) args[0]);
                            if (autoCompleteWrites) {
                                yield Future.succeededFuture(1);
                            }
                            Promise<Integer> promise = Promise.promise();
                            pendingWritePromises.add(promise);
                            yield promise.future();
                        }
                        default -> null;
                    });
        }
    }

    @Test
    void dropsQos0UnderWriteQueueBackpressureAndDrainsQos1WhenWritesComplete() {
        LocalSessionManager sessionManager = new LocalSessionManager();
        AppConfig config = buildConfig(20, 10, 2, 10);
        OutboundMessageDelivery delivery = new OutboundMessageDelivery(sessionManager, config);

        SlowEndpointHarness harness = new SlowEndpointHarness("slow-client", false);
        ClientSession session = ClientSession.builder()
                .clientId("slow-client")
                .cleanSession(true)
                .endpoint(harness.endpoint)
                .build();
        session.ensureInitialized();

        // Fill write queue to high-water mark (2 pending uncompleted writes)
        assertTrue(delivery.deliver(session, "t/1", Buffer.buffer("p1"), 0, false));
        assertTrue(delivery.deliver(session, "t/2", Buffer.buffer("p2"), 0, false));
        assertTrue(delivery.isBackpressured(session), "Session should be backpressured at high-water mark");

        // QoS 0 should now be dropped deterministically and increment dropped counter
        assertFalse(delivery.deliver(session, "t/drop", Buffer.buffer("p3"), 0, false));
        assertEquals(1L, MetricsVerticle.getMessagesDropped());
        assertEquals(2, harness.publishedTopics.size());

        // QoS 1 should be queued (not sent immediately) while backpressured
        assertTrue(delivery.deliver(session, "t/qos1", Buffer.buffer("q1"), 1, false));
        assertEquals(2, harness.publishedTopics.size(), "QoS 1 should wait in outbound queue while backpressured");
        assertEquals(1, session.getPendingQueue().size());

        // Complete pending writes -> drops below low-water mark -> automatically drains queued QoS 1
        for (Promise<Integer> p : new ArrayList<>(harness.pendingWritePromises)) {
            p.complete(1);
        }
        assertFalse(delivery.isBackpressured(session));
        assertTrue(harness.publishedTopics.contains("t/qos1"),
                "Queued QoS 1 message should drain once pending writes drop below low-water mark");
        assertTrue(session.getPendingQueue().isEmpty());
    }

    @Test
    void disconnectsChronicallyStalledClientAfterThreshold() {
        LocalSessionManager sessionManager = new LocalSessionManager();
        AppConfig config = buildConfig(10, 10, 1, 3);
        OutboundMessageDelivery delivery = new OutboundMessageDelivery(sessionManager, config);

        SlowEndpointHarness harness = new SlowEndpointHarness("stalled-client", false);
        ClientSession session = ClientSession.builder()
                .clientId("stalled-client")
                .cleanSession(true)
                .endpoint(harness.endpoint)
                .build();
        session.ensureInitialized();

        // First write saturates high-water mark (=1)
        assertTrue(delivery.deliver(session, "t/init", Buffer.buffer("x"), 0, false));
        assertTrue(harness.connected.get());

        // Three consecutive drops hit disconnect threshold=3
        assertFalse(delivery.deliver(session, "t/d1", Buffer.buffer("x"), 0, false));
        assertFalse(delivery.deliver(session, "t/d2", Buffer.buffer("x"), 0, false));
        assertTrue(harness.connected.get());

        assertFalse(delivery.deliver(session, "t/d3", Buffer.buffer("x"), 0, false));
        assertFalse(harness.connected.get(), "Chronically stalled client must be disconnected");
        assertEquals(1, harness.closeCalls.get());
        assertEquals(3L, MetricsVerticle.getMessagesDropped());
        assertEquals(1L, MetricsVerticle.getBackpressureDisconnects());
    }

    @Test
    void enforcesPerClientInflightLimitAndDropsWhenQueueFull() {
        LocalSessionManager sessionManager = new LocalSessionManager();
        AppConfig config = buildConfig(2, 1, 100, 10);
        OutboundMessageDelivery delivery = new OutboundMessageDelivery(sessionManager, config);

        SlowEndpointHarness harness = new SlowEndpointHarness("inflight-client", true);
        ClientSession session = ClientSession.builder()
                .clientId("inflight-client")
                .cleanSession(true)
                .endpoint(harness.endpoint)
                .build();
        session.ensureInitialized();

        // 2 QoS 1 messages occupy the inflight window
        assertTrue(delivery.deliver(session, "q/1", Buffer.buffer("1"), 1, false));
        assertTrue(delivery.deliver(session, "q/2", Buffer.buffer("2"), 1, false));
        assertEquals(2, session.getPendingQoS1().size());

        // 3rd QoS 1 message goes into outbound queue (maxQueue=1)
        assertTrue(delivery.deliver(session, "q/3", Buffer.buffer("3"), 1, false));
        assertEquals(1, session.getPendingQueue().size());

        // 4th QoS 1 message exceeds queue capacity -> dropped
        assertFalse(delivery.deliver(session, "q/4", Buffer.buffer("4"), 1, false));
        assertEquals(1L, MetricsVerticle.getMessagesDropped());
    }

    @Test
    void clusterMessageRouterRoutesThroughOutboundDeliveryGuard(Vertx vertx, VertxTestContext ctx) {
        LocalSessionManager sessionManager = new LocalSessionManager();
        SubscriptionManager subscriptionManager = SubscriptionManager.create(vertx);
        AppConfig config = buildConfig(1, 1, 100, 10);
        ClusterMessageRouter router = new ClusterMessageRouter(vertx, sessionManager, subscriptionManager, config);

        SlowEndpointHarness harness = new SlowEndpointHarness("cluster-sub", true);
        ClientSession session = ClientSession.builder()
                .clientId("cluster-sub")
                .cleanSession(true)
                .endpoint(harness.endpoint)
                .context(vertx.getOrCreateContext())
                .build();
        session.ensureInitialized();
        sessionManager.updateSession(session);
        subscriptionManager.addSubscription("cluster-sub", "alerts/#", 1);

        // Route 3 QoS 1 messages via ClusterMessageRouter: 1 sent inflight, 1 queued, 1 dropped
        router.routeToClient("cluster-sub", "alerts/1", "a".getBytes(), 1, false);
        router.routeToClient("cluster-sub", "alerts/2", "b".getBytes(), 1, false);
        router.routeToClient("cluster-sub", "alerts/3", "c".getBytes(), 1, false);

        vertx.setTimer(100, id -> ctx.verify(() -> {
            assertEquals(1, harness.publishedTopics.size(), "Only 1 message should be inflight");
            assertEquals(1, session.getPendingQoS1().size());
            assertEquals(1, session.getPendingQueue().size());
            assertEquals(1L, MetricsVerticle.getMessagesDropped());
            router.stop();
            ctx.completeNow();
        }));
    }

    @Test
    void invokesOnAcceptedBeforeEndpointPublishAndSkipsWhenDropped() {
        LocalSessionManager sessionManager = new LocalSessionManager();
        AppConfig config = buildConfig(10, 10, 1, 10);
        OutboundMessageDelivery delivery = new OutboundMessageDelivery(sessionManager, config);

        List<String> events = new ArrayList<>();
        List<Promise<Integer>> pending = new ArrayList<>();
        MqttEndpoint endpoint = (MqttEndpoint) Proxy.newProxyInstance(
                MqttEndpoint.class.getClassLoader(),
                new Class<?>[]{MqttEndpoint.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "clientIdentifier" -> "order-client";
                    case "isConnected" -> true;
                    case "publish" -> {
                        events.add("publish:" + args[0]);
                        Promise<Integer> p = Promise.promise();
                        pending.add(p);
                        yield p.future();
                    }
                    default -> null;
                });

        ClientSession session = ClientSession.builder()
                .clientId("order-client")
                .cleanSession(true)
                .endpoint(endpoint)
                .build();
        session.ensureInitialized();

        // First QoS 0 write is accepted: onAccepted must execute strictly before endpoint.publish
        assertTrue(delivery.deliver(session, "sensors/1", Buffer.buffer("a"), 0, false,
                () -> events.add("accepted:sensors/1")));
        assertEquals(List.of("accepted:sensors/1", "publish:sensors/1"), events);

        // Second QoS 0 write is dropped under backpressure: onAccepted must NOT execute
        assertFalse(delivery.deliver(session, "sensors/2", Buffer.buffer("b"), 0, false,
                () -> events.add("accepted:sensors/2")));
        assertEquals(List.of("accepted:sensors/1", "publish:sensors/1"), events);
    }
}
