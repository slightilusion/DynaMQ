package org.dynabot.benchmark;

import io.vertx.core.json.JsonObject;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Thread-safe latency and throughput recorder for DynaMQ MQTT benchmarks.
 * Computes exact percentile latencies (p50, p95, p99) in milliseconds from nanosecond samples.
 */
public final class BenchmarkStats {

    private final ConcurrentLinkedQueue<Long> latencySamplesNanos = new ConcurrentLinkedQueue<>();
    private final AtomicLong sentCount = new AtomicLong();
    private final AtomicLong receivedCount = new AtomicLong();
    private final AtomicLong failedCount = new AtomicLong();
    private final AtomicInteger connectedCount = new AtomicInteger();
    private final AtomicInteger disconnectedCount = new AtomicInteger();

    public void recordLatencyNanos(long nanos) {
        if (nanos >= 0L) {
            latencySamplesNanos.add(nanos);
        }
    }

    public void incrementSent() {
        sentCount.incrementAndGet();
    }

    public void incrementReceived() {
        receivedCount.incrementAndGet();
    }

    public void incrementFailed() {
        failedCount.incrementAndGet();
    }

    public void incrementConnected() {
        connectedCount.incrementAndGet();
    }

    public void incrementDisconnected() {
        disconnectedCount.incrementAndGet();
    }

    public long getSentCount() {
        return sentCount.get();
    }

    public long getReceivedCount() {
        return receivedCount.get();
    }

    public long getFailedCount() {
        return failedCount.get();
    }

    public int getConnectedCount() {
        return connectedCount.get();
    }

    public int getDisconnectedCount() {
        return disconnectedCount.get();
    }

    /**
     * Computes a percentile summary from all recorded nanosecond latency samples.
     */
    public LatencySummary computeLatencySummary() {
        Long[] boxed = latencySamplesNanos.toArray(new Long[0]);
        if (boxed.length == 0) {
            return LatencySummary.EMPTY;
        }
        long[] sorted = new long[boxed.length];
        long sum = 0L;
        for (int i = 0; i < boxed.length; i++) {
            long val = boxed[i];
            sorted[i] = val;
            sum += val;
        }
        Arrays.sort(sorted);

        double minMs = nanosToMs(sorted[0]);
        double maxMs = nanosToMs(sorted[sorted.length - 1]);
        double avgMs = nanosToMs((double) sum / sorted.length);
        double p50Ms = nanosToMs(percentileValue(sorted, 0.50));
        double p95Ms = nanosToMs(percentileValue(sorted, 0.95));
        double p99Ms = nanosToMs(percentileValue(sorted, 0.99));

        return new LatencySummary(sorted.length, minMs, avgMs, p50Ms, p95Ms, p99Ms, maxMs);
    }

    static long percentileValue(long[] sortedAscending, double percentile) {
        if (sortedAscending.length == 0) {
            return 0L;
        }
        int index = (int) Math.ceil(percentile * sortedAscending.length) - 1;
        int clamped = Math.max(0, Math.min(sortedAscending.length - 1, index));
        return sortedAscending[clamped];
    }

    private static double nanosToMs(double nanos) {
        return nanos / 1_000_000.0;
    }

    public record LatencySummary(
            int sampleCount,
            double minMs,
            double avgMs,
            double p50Ms,
            double p95Ms,
            double p99Ms,
            double maxMs) {

        public static final LatencySummary EMPTY = new LatencySummary(0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0);

        public JsonObject toJson() {
            return new JsonObject()
                    .put("samples", sampleCount)
                    .put("minMs", round3(minMs))
                    .put("avgMs", round3(avgMs))
                    .put("p50Ms", round3(p50Ms))
                    .put("p95Ms", round3(p95Ms))
                    .put("p99Ms", round3(p99Ms))
                    .put("maxMs", round3(maxMs));
        }

        public String formatCompact() {
            return String.format(Locale.ROOT,
                    "samples=%d min=%.2fms avg=%.2fms p50=%.2fms p95=%.2fms p99=%.2fms max=%.2fms",
                    sampleCount, minMs, avgMs, p50Ms, p95Ms, p99Ms, maxMs);
        }
    }

    public record ScenarioReport(
            String scenario,
            long durationMs,
            int connected,
            int disconnected,
            long sent,
            long received,
            long failed,
            double throughputPerSec,
            LatencySummary latency,
            Map<String, Object> details) {

        public ScenarioReport {
            details = details == null
                    ? Collections.emptyMap()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(details));
        }

        public JsonObject toJson() {
            JsonObject json = new JsonObject()
                    .put("scenario", scenario)
                    .put("durationMs", durationMs)
                    .put("connected", connected)
                    .put("disconnected", disconnected)
                    .put("sent", sent)
                    .put("received", received)
                    .put("failed", failed)
                    .put("throughputPerSec", round3(throughputPerSec))
                    .put("latency", latency.toJson());
            if (!details.isEmpty()) {
                JsonObject detailsJson = new JsonObject();
                for (Map.Entry<String, Object> entry : details.entrySet()) {
                    detailsJson.put(entry.getKey(), entry.getValue());
                }
                json.put("details", detailsJson);
            }
            return json;
        }

        public String formatHuman() {
            StringBuilder sb = new StringBuilder();
            sb.append(String.format(Locale.ROOT,
                    "[%s] duration=%dms connected=%d disconnected=%d sent=%d received=%d failed=%d throughput=%.1f/s",
                    scenario, durationMs, connected, disconnected, sent, received, failed, throughputPerSec));
            if (latency.sampleCount() > 0) {
                sb.append(" | latency: ").append(latency.formatCompact());
            }
            if (!details.isEmpty()) {
                sb.append(" | details: ").append(details);
            }
            return sb.toString();
        }
    }

    static double round3(double value) {
        return Math.round(value * 1000.0) / 1000.0;
    }
}
