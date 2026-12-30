package org.dynabot.benchmark;

import com.hazelcast.config.Config;
import io.vertx.core.DeploymentOptions;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.VertxOptions;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import io.vertx.spi.cluster.hazelcast.HazelcastClusterManager;
import org.dynabot.TestConfigs;
import org.dynabot.cluster.ClusterMessageRouter;
import org.dynabot.config.AppConfig;
import org.dynabot.mqtt.MqttBrokerVerticle;
import org.dynabot.retain.LocalRetainMessageStore;
import org.dynabot.session.LocalSessionManager;
import org.dynabot.session.SessionManager;
import org.dynabot.subscription.SubscriptionManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.io.IOException;
import java.net.ServerSocket;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Fast, deterministic CI verification suite for the DynaMQ MQTT benchmark harness.
 * Covers all 5 Phase 3 verification areas:
 * 1. Multi-client concurrent connections & clean disconnect lifecycle
 * 2. QoS 0 / QoS 1 / QoS 2 publish/subscribe throughput and latency percentiles (p50/p95/p99)
 * 3. Backpressure & memory-bound protection (bounded retain cache & tight inflight/queue caps)
 * 4. Shared subscriptions ($share/{group}/{filter}) load-balancing distribution
 * 5. Multi-node Hazelcast cluster routing publish/subscribe throughput
 */
@ExtendWith(VertxExtension.class)
class MqttBenchmarkSuiteTest {

    private int findFreePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            socket.setReuseAddress(true);
            return socket.getLocalPort();
        }
    }

    private JsonObject standaloneBrokerConfig(int port, JsonObject mqttOverrides) {
        JsonObject mqtt = new JsonObject()
                .put("max-inflight-messages", 20)
                .put("max-queued-messages", 200)
                .put("retry-interval-ms", 1000L)
                .put("max-retries", 3);
        if (mqttOverrides != null) {
            mqtt.mergeIn(mqttOverrides);
        }
        return TestConfigs.withTestSecurity(new JsonObject().put("dynamq", new JsonObject()
                .put("server", new JsonObject().put("port", port).put("verticle-instances", 1))
                .put("mqtt", mqtt)
                .put("cluster", new JsonObject().put("enabled", false).put("node-name", "bench-standalone"))
                .put("redis", new JsonObject().put("enabled", false))
                .put("kafka", new JsonObject().put("enabled", false))
                .put("metrics", new JsonObject().put("enabled", false))
                .put("auth", new JsonObject().put("enabled", false))
                .put("acl", new JsonObject().put("enabled", false))));
    }

    @Test
    void verifiesConcurrentConnectionsAndCleanDisconnectLifecycle(Vertx vertx, VertxTestContext ctx) throws Exception {
        int port = findFreePort();
        DeploymentOptions options = new DeploymentOptions().setConfig(standaloneBrokerConfig(port, null));

        vertx.deployVerticle(new MqttBrokerVerticle(), options)
                .compose(depId -> {
                    MqttBenchmarkRunner runner = new MqttBenchmarkRunner(vertx);
                    BenchmarkConfig config = BenchmarkConfig.builder()
                            .target("127.0.0.1", port)
                            .scenario(BenchmarkConfig.SCENARIO_CONNECTIONS)
                            .clients(24)
                            .timeoutSeconds(10)
                            .build();
                    return runner.runConnectionsScenario(config);
                })
                .onComplete(ctx.succeeding(report -> ctx.verify(() -> {
                    assertEquals(24, report.connected(), "All 24 concurrent clients must connect");
                    assertEquals(24, report.disconnected(), "All 24 clients must disconnect cleanly");
                    assertEquals(0L, report.failed(), "Zero connection failures expected");
                    assertTrue(report.throughputPerSec() > 0.0, "Connection rate must be positive");
                    assertLatencyMonotonic(report.latency(), 24);
                    ctx.completeNow();
                })));
    }

    @Test
    void verifiesQoS0QoS1QoS2ThroughputAndLatencyPercentiles(Vertx vertx, VertxTestContext ctx) throws Exception {
        int port = findFreePort();
        DeploymentOptions options = new DeploymentOptions().setConfig(standaloneBrokerConfig(port, null));
        MqttBenchmarkRunner runner = new MqttBenchmarkRunner(vertx);

        vertx.deployVerticle(new MqttBrokerVerticle(), options)
                .compose(depId -> {
                    BenchmarkConfig qos0Cfg = BenchmarkConfig.builder()
                            .target("127.0.0.1", port)
                            .scenario(BenchmarkConfig.SCENARIO_PUBSUB)
                            .clients(2)
                            .subscribers(2)
                            .messagesPerClient(15)
                            .qos(0)
                            .payloadBytes(64)
                            .timeoutSeconds(10)
                            .build();
                    BenchmarkConfig qos1Cfg = BenchmarkConfig.builder()
                            .target("127.0.0.1", port)
                            .scenario(BenchmarkConfig.SCENARIO_PUBSUB)
                            .clients(2)
                            .subscribers(2)
                            .messagesPerClient(15)
                            .qos(1)
                            .payloadBytes(64)
                            .timeoutSeconds(10)
                            .build();
                    BenchmarkConfig qos2Cfg = BenchmarkConfig.builder()
                            .target("127.0.0.1", port)
                            .scenario(BenchmarkConfig.SCENARIO_PUBSUB)
                            .clients(2)
                            .subscribers(2)
                            .messagesPerClient(10)
                            .qos(2)
                            .payloadBytes(64)
                            .timeoutSeconds(10)
                            .build();

                    return runner.runPubSubScenario(qos0Cfg)
                            .compose(r0 -> runner.runPubSubScenario(qos1Cfg)
                                    .compose(r1 -> runner.runPubSubScenario(qos2Cfg)
                                            .map(r2 -> List.of(r0, r1, r2))));
                })
                .onComplete(ctx.succeeding(reports -> ctx.verify(() -> {
                    BenchmarkStats.ScenarioReport qos0 = reports.get(0);
                    BenchmarkStats.ScenarioReport qos1 = reports.get(1);
                    BenchmarkStats.ScenarioReport qos2 = reports.get(2);

                    // QoS 0: all sent, positive delivery and monotonic latency percentiles
                    assertEquals(30L, qos0.sent());
                    assertTrue(qos0.received() > 0L, "QoS 0 must deliver messages");
                    assertTrue(qos0.throughputPerSec() > 0.0);
                    assertLatencyMonotonic(qos0.latency(), (int) qos0.received());

                    // QoS 1: 100% delivery (2 pubs * 15 msgs * 2 subs = 60 deliveries)
                    assertEquals(30L, qos1.sent());
                    assertEquals(60L, qos1.received(), "QoS 1 must deliver all expected messages");
                    assertEquals(0L, qos1.failed());
                    assertTrue(qos1.throughputPerSec() > 0.0);
                    assertLatencyMonotonic(qos1.latency(), 60);

                    // QoS 2: 100% exactly-once delivery (2 pubs * 10 msgs * 2 subs = 40 deliveries)
                    assertEquals(20L, qos2.sent());
                    assertEquals(40L, qos2.received(), "QoS 2 must deliver all expected messages");
                    assertEquals(0L, qos2.failed());
                    assertTrue(qos2.throughputPerSec() > 0.0);
                    assertLatencyMonotonic(qos2.latency(), 40);

                    ctx.completeNow();
                })));
    }

    @Test
    void verifiesBackpressureAndBoundedRetainCacheProtection(Vertx vertx, VertxTestContext ctx) throws Exception {
        int port = findFreePort();
        JsonObject tightBounds = new JsonObject()
                .put("retain-max-entries", 10)
                .put("retain-max-payload-bytes", 8192L)
                .put("max-inflight-messages", 4)
                .put("max-queued-messages", 10)
                .put("outbound-write-queue-high-water-mark", 8)
                .put("backpressure-disconnect-threshold", 50);

        JsonObject rawConfig = standaloneBrokerConfig(port, tightBounds);
        AppConfig appConfig = new AppConfig(rawConfig);
        LocalRetainMessageStore retainStore = new LocalRetainMessageStore(
                appConfig.getRetainMaxEntries(),
                appConfig.getRetainMaxPayloadBytes(),
                appConfig.getRetainTtlSeconds());
        SessionManager sessionManager = new LocalSessionManager();
        SubscriptionManager subscriptionManager = SubscriptionManager.create(vertx);

        DeploymentOptions options = new DeploymentOptions().setConfig(rawConfig);
        vertx.deployVerticle(
                new MqttBrokerVerticle(sessionManager, subscriptionManager, null, retainStore),
                options)
                .compose(depId -> {
                    MqttBenchmarkRunner runner = new MqttBenchmarkRunner(vertx);
                    BenchmarkConfig config = BenchmarkConfig.builder()
                            .target("127.0.0.1", port)
                            .scenario(BenchmarkConfig.SCENARIO_BACKPRESSURE)
                            .messagesPerClient(30)
                            .payloadBytes(256)
                            .timeoutSeconds(10)
                            .build();
                    return runner.runBackpressureScenario(config)
                            .compose(report -> retainStore.list("", "0", 100)
                                    .map(page -> java.util.Map.entry(report, page)));
                })
                .onComplete(ctx.succeeding(entry -> ctx.verify(() -> {
                    BenchmarkStats.ScenarioReport report = entry.getKey();
                    var page = entry.getValue();
                    long totalBytes = page.messages().stream()
                            .mapToLong(m -> m.getPayload() != null ? m.getPayload().length : 0L)
                            .sum();
                    assertEquals(Boolean.TRUE, report.details().get("brokerResponsiveAfterBurst"),
                            "Broker must remain responsive to healthy clients after burst");
                    assertTrue(page.messages().size() <= 10,
                            "Retain store must stay strictly bounded at <= 10 entries, got: " + page.messages().size());
                    assertTrue(totalBytes <= 8192L,
                            "Retain store payload bytes must stay within budget, got: " + totalBytes);
                    assertTrue(report.sent() > 0L);
                    ctx.completeNow();
                })));
    }

    @Test
    void verifiesSharedSubscriptionLoadBalancingDistribution(Vertx vertx, VertxTestContext ctx) throws Exception {
        int port = findFreePort();
        DeploymentOptions options = new DeploymentOptions().setConfig(standaloneBrokerConfig(port, null));

        vertx.deployVerticle(new MqttBrokerVerticle(), options)
                .compose(depId -> {
                    MqttBenchmarkRunner runner = new MqttBenchmarkRunner(vertx);
                    BenchmarkConfig config = BenchmarkConfig.builder()
                            .target("127.0.0.1", port)
                            .scenario(BenchmarkConfig.SCENARIO_SHARED)
                            .clients(2)
                            .subscribers(3)
                            .messagesPerClient(15)
                            .qos(1)
                            .sharedGroup("bench-workers")
                            .timeoutSeconds(10)
                            .build();
                    return runner.runSharedSubscriptionScenario(config);
                })
                .onComplete(ctx.succeeding(report -> ctx.verify(() -> {
                    long expected = (Long) report.details().get("expectedDeliveries");
                    assertEquals(expected, report.received(),
                            "Shared subscription must deliver each message exactly once across the group");
                    int minPerSub = (Integer) report.details().get("minPerSubscriber");
                    int maxPerSub = (Integer) report.details().get("maxPerSubscriber");
                    assertTrue(minPerSub > 0,
                            "Every subscriber in the shared group must receive messages, counts="
                                    + report.details().get("perSubscriberCounts"));
                    assertTrue(maxPerSub - minPerSub <= 2,
                            "Round-robin shared subscription distribution should be balanced, counts="
                                    + report.details().get("perSubscriberCounts"));
                    assertLatencyMonotonic(report.latency(), (int) expected);
                    ctx.completeNow();
                })));
    }

    @Test
    void verifiesMultiNodeClusterRoutingThroughputAndLatency(VertxTestContext ctx) throws Exception {
        int mqttPortA = findFreePort();
        int mqttPortB = findFreePort();
        int hzPortA = findFreePort();
        int hzPortB = findFreePort();
        String clusterName = "dynamq-bench-" + UUID.randomUUID().toString().substring(0, 8);

        VertxOptions optsA = createLoopbackClusterOptions(clusterName, hzPortA, hzPortB);
        VertxOptions optsB = createLoopbackClusterOptions(clusterName, hzPortB, hzPortA);

        Future<Vertx> fA = Vertx.clusteredVertx(optsA);
        Future<Vertx> fB = Vertx.clusteredVertx(optsB);

        Vertx[] nodes = new Vertx[2];
        ClusterMessageRouter[] routers = new ClusterMessageRouter[2];

        Future.all(fA, fB)
                .compose(cf -> {
                    Vertx nodeA = fA.result();
                    Vertx nodeB = fB.result();
                    nodes[0] = nodeA;
                    nodes[1] = nodeB;

                    JsonObject cfgA = createClusterNodeConfig(mqttPortA, "bench-node-a");
                    JsonObject cfgB = createClusterNodeConfig(mqttPortB, "bench-node-b");

                    AppConfig appCfgA = new AppConfig(cfgA);
                    AppConfig appCfgB = new AppConfig(cfgB);
                    SessionManager smA = SessionManager.create(nodeA, appCfgA);
                    SubscriptionManager subA = SubscriptionManager.create(nodeA);
                    routers[0] = new ClusterMessageRouter(nodeA, smA, subA, appCfgA);

                    SessionManager smB = SessionManager.create(nodeB, appCfgB);
                    SubscriptionManager subB = SubscriptionManager.create(nodeB);
                    routers[1] = new ClusterMessageRouter(nodeB, smB, subB, appCfgB);

                    DeploymentOptions depA = new DeploymentOptions().setInstances(2).setConfig(cfgA);
                    DeploymentOptions depB = new DeploymentOptions().setInstances(2).setConfig(cfgB);

                    return Future.all(
                            nodeA.deployVerticle(() -> new MqttBrokerVerticle(smA, subA, routers[0]), depA),
                            nodeB.deployVerticle(() -> new MqttBrokerVerticle(smB, subB, routers[1]), depB)
                    ).compose(deployed -> {
                        MqttBenchmarkRunner runner = new MqttBenchmarkRunner(nodeA);
                        BenchmarkConfig benchCfg = BenchmarkConfig.builder()
                                .targets(List.of(
                                        new BenchmarkConfig.Target("127.0.0.1", mqttPortA),
                                        new BenchmarkConfig.Target("127.0.0.1", mqttPortB)))
                                .scenario(BenchmarkConfig.SCENARIO_PUBSUB)
                                .clients(2)
                                .subscribers(2)
                                .messagesPerClient(10)
                                .qos(1)
                                .payloadBytes(64)
                                .timeoutSeconds(15)
                                .build();
                        return runner.runPubSubScenario(benchCfg);
                    });
                })
                .onComplete(ar -> {
                    cleanupClusterNodes(nodes, routers);
                    if (ar.failed()) {
                        ctx.failNow(ar.cause());
                        return;
                    }
                    BenchmarkStats.ScenarioReport report = ar.result();
                    ctx.verify(() -> {
                        assertEquals(Boolean.TRUE, report.details().get("crossNode"));
                        assertEquals(20L, report.sent());
                        assertEquals(40L, report.received(),
                                "All cross-node messages must be delivered from Node A to Node B subscribers");
                        assertEquals(0L, report.failed());
                        assertTrue(report.throughputPerSec() > 0.0);
                        assertLatencyMonotonic(report.latency(), 40);
                        ctx.completeNow();
                    });
                });
    }

    private void cleanupClusterNodes(Vertx[] nodes, ClusterMessageRouter[] routers) {
        for (ClusterMessageRouter router : routers) {
            if (router != null) {
                try {
                    router.stop();
                } catch (Exception ignored) {
                }
            }
        }
        for (Vertx node : nodes) {
            if (node != null) {
                try {
                    node.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
                } catch (Exception ignored) {
                }
            }
        }
    }

    private VertxOptions createLoopbackClusterOptions(String clusterName, int hzPort, int peerHzPort) {
        Config hzConfig = new Config();
        hzConfig.setClusterName(clusterName);
        hzConfig.getNetworkConfig().setPort(hzPort).setPortAutoIncrement(false);
        hzConfig.getNetworkConfig().getInterfaces().setEnabled(true).addInterface("127.0.0.1");
        hzConfig.getNetworkConfig().getJoin().getMulticastConfig().setEnabled(false);
        hzConfig.getNetworkConfig().getJoin().getTcpIpConfig()
                .setEnabled(true)
                .addMember("127.0.0.1:" + hzPort)
                .addMember("127.0.0.1:" + peerHzPort);

        VertxOptions options = new VertxOptions()
                .setClusterManager(new HazelcastClusterManager(hzConfig));
        options.getEventBusOptions().setHost("127.0.0.1");
        return options;
    }

    private JsonObject createClusterNodeConfig(int mqttPort, String nodeName) {
        return TestConfigs.withTestSecurity(new JsonObject().put("dynamq", new JsonObject()
                .put("server", new JsonObject().put("port", mqttPort).put("verticle-instances", 2))
                .put("auth", new JsonObject().put("enabled", false))
                .put("acl", new JsonObject().put("enabled", false))
                .put("cluster", new JsonObject()
                        .put("enabled", true)
                        .put("type", "hazelcast")
                        .put("node-name", nodeName))
                .put("redis", new JsonObject().put("enabled", false))
                .put("kafka", new JsonObject().put("enabled", false))
                .put("metrics", new JsonObject().put("enabled", false))));
    }

    private static void assertLatencyMonotonic(BenchmarkStats.LatencySummary latency, int expectedSamples) {
        assertEquals(expectedSamples, latency.sampleCount(), "Latency sample count mismatch");
        assertTrue(latency.minMs() >= 0.0, "minMs must be >= 0");
        assertTrue(latency.minMs() <= latency.p50Ms() + 1e-6, "minMs <= p50Ms");
        assertTrue(latency.p50Ms() <= latency.p95Ms() + 1e-6, "p50Ms <= p95Ms");
        assertTrue(latency.p95Ms() <= latency.p99Ms() + 1e-6, "p95Ms <= p99Ms");
        assertTrue(latency.p99Ms() <= latency.maxMs() + 1e-6, "p99Ms <= maxMs");
    }
}
