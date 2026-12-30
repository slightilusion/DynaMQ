package org.dynabot.benchmark;

import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class BenchmarkStatsTest {

    @Test
    void computesExactPercentilesAndSummary() {
        BenchmarkStats stats = new BenchmarkStats();
        for (int i = 1; i <= 100; i++) {
            stats.recordLatencyNanos(i * 1_000_000L); // 1ms .. 100ms
            stats.incrementSent();
            stats.incrementReceived();
        }
        stats.incrementConnected();
        stats.incrementDisconnected();

        BenchmarkStats.LatencySummary summary = stats.computeLatencySummary();
        assertEquals(100, summary.sampleCount());
        assertEquals(1.0, summary.minMs(), 0.001);
        assertEquals(50.5, summary.avgMs(), 0.001);
        assertEquals(50.0, summary.p50Ms(), 0.001);
        assertEquals(95.0, summary.p95Ms(), 0.001);
        assertEquals(99.0, summary.p99Ms(), 0.001);
        assertEquals(100.0, summary.maxMs(), 0.001);

        BenchmarkStats.ScenarioReport report = new BenchmarkStats.ScenarioReport(
                "pubsub-qos1", 1000L, 1, 1, 100, 100, 0, 100.0, summary, Map.of("qos", 1));
        JsonObject json = report.toJson();
        assertEquals("pubsub-qos1", json.getString("scenario"));
        assertEquals(100, json.getLong("received"));
        assertEquals(99.0, json.getJsonObject("latency").getDouble("p99Ms"), 0.001);
        assertTrue(report.formatHuman().contains("p95=95.00ms"));
    }

    @Test
    void emptyStatsReturnZeroSummary() {
        BenchmarkStats stats = new BenchmarkStats();
        BenchmarkStats.LatencySummary summary = stats.computeLatencySummary();
        assertEquals(0, summary.sampleCount());
        assertEquals(0.0, summary.p50Ms(), 0.001);
        assertEquals(0.0, summary.p99Ms(), 0.001);
    }

    @Test
    void parsesCliArgumentsForSingleAndClusterTargets() {
        BenchmarkConfig single = BenchmarkConfig.fromArgs(new String[]{
                "--host", "10.0.0.5",
                "--port", "1880",
                "--scenario", "pubsub",
                "--clients", "12",
                "--subscribers", "3",
                "--messages", "40",
                "--qos", "2",
                "--payload-bytes", "128",
                "--shared-group", "grpA",
                "--username", "user1",
                "--password", "secret",
                "--ssl",
                "--timeout", "15",
                "--json"
        });
        assertEquals(List.of(new BenchmarkConfig.Target("10.0.0.5", 1880)), single.getTargets());
        assertEquals("pubsub", single.getScenario());
        assertEquals(12, single.getClients());
        assertEquals(3, single.getSubscribers());
        assertEquals(40, single.getMessagesPerClient());
        assertEquals(2, single.getQos());
        assertEquals(128, single.getPayloadBytes());
        assertEquals("grpA", single.getSharedGroup());
        assertEquals("user1", single.getUsername());
        assertEquals("secret", single.getPassword());
        assertTrue(single.isSsl());
        assertEquals(15, single.getTimeoutSeconds());
        assertTrue(single.isJsonOutput());

        BenchmarkConfig multiPort = BenchmarkConfig.fromArgs(new String[]{
                "--host", "127.0.0.1", "--ports", "1883,1884,1885"
        });
        assertEquals(3, multiPort.getTargets().size());
        assertEquals(1884, multiPort.getTargets().get(1).port());

        BenchmarkConfig multiTarget = BenchmarkConfig.fromArgs(new String[]{
                "--targets", "node1:1883,node2:1884"
        });
        assertEquals(List.of(
                new BenchmarkConfig.Target("node1", 1883),
                new BenchmarkConfig.Target("node2", 1884)), multiTarget.getTargets());

        BenchmarkConfig help = BenchmarkConfig.fromArgs(new String[]{"--help"});
        assertTrue(help.isHelpRequested());
        assertTrue(BenchmarkConfig.usage().contains("--scenario"));
    }

    @Test
    void rejectsInvalidCliArguments() {
        assertThrows(IllegalArgumentException.class, () -> BenchmarkConfig.fromArgs(new String[]{"--qos", "3"}));
        assertThrows(IllegalArgumentException.class, () -> BenchmarkConfig.fromArgs(new String[]{"--clients", "0"}));
        assertThrows(IllegalArgumentException.class, () -> BenchmarkConfig.fromArgs(new String[]{"--targets", "badtarget"}));
        assertThrows(IllegalArgumentException.class, () -> BenchmarkConfig.fromArgs(new String[]{"--unknown"}));
    }
}
