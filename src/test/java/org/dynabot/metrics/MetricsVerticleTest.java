package org.dynabot.metrics;

import io.micrometer.prometheus.PrometheusConfig;
import io.micrometer.prometheus.PrometheusMeterRegistry;
import io.vertx.core.DeploymentOptions;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.VertxOptions;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import io.vertx.micrometer.MicrometerMetricsOptions;
import io.vertx.micrometer.VertxPrometheusOptions;
import org.dynabot.DynaMQApplication;
import org.dynabot.config.AppConfig;
import org.dynabot.health.HealthProbeService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.net.ServerSocket;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(VertxExtension.class)
class MetricsVerticleTest {

    private Vertx metricsVertx;
    private int metricsPort;

    @BeforeEach
    void setUp() throws Exception {
        MetricsVerticle.resetInMemoryMetrics();
        try (ServerSocket socket = new ServerSocket(0)) {
            metricsPort = socket.getLocalPort();
        }
    }

    @AfterEach
    void tearDown() {
        if (metricsVertx != null) {
            metricsVertx.close().toCompletionStage().toCompletableFuture().join();
            metricsVertx = null;
        }
    }

    @Test
    void testPrometheusScrapeCountersGaugesTimersAndJvmMetrics(VertxTestContext testContext) throws Throwable {
        PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        DynaMQApplication.registerJvmMetrics(registry);

        VertxOptions options = new VertxOptions()
                .setMetricsOptions(new MicrometerMetricsOptions()
                        .setPrometheusOptions(new VertxPrometheusOptions().setEnabled(true))
                        .setMicrometerRegistry(registry)
                        .setEnabled(true));
        metricsVertx = Vertx.vertx(options);

        JsonObject config = new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("cluster", new JsonObject().put("enabled", false).put("node-name", "test-node"))
                        .put("redis", new JsonObject().put("enabled", false))
                        .put("kafka", new JsonObject().put("enabled", false))
                        .put("metrics", new JsonObject().put("enabled", true).put("port", metricsPort).put("path", "/metrics")));

        AppConfig appConfig = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(config));
        HealthProbeService probeService = new HealthProbeService(metricsVertx, appConfig);

        metricsVertx.deployVerticle(new MetricsVerticle(probeService), new DeploymentOptions().setConfig(org.dynabot.TestConfigs.withTestSecurity(config)))
                .compose(id -> {
                    MetricsVerticle.incrementActiveConnections();
                    MetricsVerticle.incrementRejectedConnections();
                    MetricsVerticle.incrementMessagesReceived(0);
                    MetricsVerticle.incrementMessagesReceived(1);
                    MetricsVerticle.incrementMessagesReceived(2);
                    MetricsVerticle.incrementMessagesSent();
                    MetricsVerticle.incrementSubscriptions(3);
                    MetricsVerticle.decrementSubscriptions(1);
                    MetricsVerticle.incrementKafkaSuccess();
                    MetricsVerticle.incrementKafkaFailed();
                    MetricsVerticle.incrementMessagesDropped();
                    MetricsVerticle.incrementBackpressureDisconnects();
                    MetricsVerticle.incrementRetainEvictions();
                    MetricsVerticle.incrementRejectedSubscriptions();
                    MetricsVerticle.recordPublishLatency(TimeUnit.MILLISECONDS.toNanos(5));
                    MetricsVerticle.recordKafkaPublishLatency(TimeUnit.MILLISECONDS.toNanos(12));

                    HttpClient client = metricsVertx.createHttpClient();
                    return client.request(HttpMethod.GET, metricsPort, "localhost", "/metrics")
                            .compose(req -> req.send().compose(resp -> resp.body().map(body -> new Object[]{resp.statusCode(), body.toString()})));
                })
                .onComplete(testContext.succeeding(result -> testContext.verify(() -> {
                    int status = (int) result[0];
                    String scrape = (String) result[1];

                    assertEquals(200, status);

                    // Monotonic counters
                    assertTrue(scrape.contains("# TYPE dynamq_connections_total counter"), scrape);
                    assertTrue(scrape.contains("# TYPE dynamq_connections_rejected_total counter"), scrape);
                    assertTrue(scrape.contains("# TYPE dynamq_messages_received_total counter"), scrape);
                    assertTrue(scrape.contains("# TYPE dynamq_messages_sent_total counter"), scrape);
                    assertTrue(scrape.contains("# TYPE dynamq_messages_qos0_total counter"), scrape);
                    assertTrue(scrape.contains("# TYPE dynamq_messages_qos1_total counter"), scrape);
                    assertTrue(scrape.contains("# TYPE dynamq_messages_qos2_total counter"), scrape);
                    assertTrue(scrape.contains("# TYPE dynamq_kafka_publish_success_total counter"), scrape);
                    assertTrue(scrape.contains("# TYPE dynamq_kafka_publish_failed_total counter"), scrape);
                    assertTrue(scrape.contains("# TYPE dynamq_messages_dropped_total counter"), scrape);
                    assertTrue(scrape.contains("# TYPE dynamq_connections_backpressure_disconnects_total counter"), scrape);
                    assertTrue(scrape.contains("# TYPE dynamq_retain_evictions_total counter"), scrape);
                    assertTrue(scrape.contains("# TYPE dynamq_subscriptions_rejected_total counter"), scrape);

                    // Point-in-time gauges
                    assertTrue(scrape.contains("# TYPE dynamq_connections_active gauge"), scrape);
                    assertTrue(scrape.contains("dynamq_connections_active 1.0"), scrape);
                    assertTrue(scrape.contains("# TYPE dynamq_subscriptions_count gauge"), scrape);
                    assertTrue(scrape.contains("dynamq_subscriptions_count 2.0"), scrape);

                    // Latency histogram timers
                    assertTrue(scrape.contains("dynamq_mqtt_publish_latency_seconds_bucket"), scrape);
                    assertTrue(scrape.contains("dynamq_mqtt_publish_latency_seconds_count 1.0"), scrape);
                    assertTrue(scrape.contains("dynamq_kafka_publish_latency_seconds_bucket"), scrape);
                    assertTrue(scrape.contains("dynamq_kafka_publish_latency_seconds_count 1.0"), scrape);

                    // JVM binders
                    assertTrue(scrape.contains("jvm_memory_used_bytes"), scrape);
                    assertTrue(scrape.contains("jvm_threads_live_threads"), scrape);
                    assertTrue(scrape.contains("jvm_classes_loaded_classes"), scrape);
                    assertTrue(scrape.contains("system_cpu_count"), scrape);

                    testContext.completeNow();
                })));

        assertTrue(testContext.awaitCompletion(10, TimeUnit.SECONDS));
    }

    @Test
    void testHealthLivenessAndReadyReadinessProbes(VertxTestContext testContext) throws Throwable {
        PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        metricsVertx = Vertx.vertx(new VertxOptions()
                .setMetricsOptions(new MicrometerMetricsOptions()
                        .setPrometheusOptions(new VertxPrometheusOptions().setEnabled(true))
                        .setMicrometerRegistry(registry)
                        .setEnabled(true)));

        JsonObject config = new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("cluster", new JsonObject().put("enabled", false).put("node-name", "test-node"))
                        .put("redis", new JsonObject().put("enabled", true))
                        .put("kafka", new JsonObject().put("enabled", true).put("bootstrap-servers", "localhost:9092"))
                        .put("metrics", new JsonObject().put("enabled", true).put("port", metricsPort).put("path", "/metrics")));

        AppConfig appConfig = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(config));
        AtomicBoolean redisUp = new AtomicBoolean(true);

        HealthProbeService probeService = new HealthProbeService(
                metricsVertx,
                appConfig,
                1000L,
                0L, // no cache for this test
                () -> Future.succeededFuture(redisUp.get()
                        ? HealthProbeService.ComponentHealth.up("redis")
                        : HealthProbeService.ComponentHealth.down("redis", "connection refused")),
                () -> Future.succeededFuture(HealthProbeService.ComponentHealth.up("kafka")),
                () -> Future.succeededFuture(HealthProbeService.ComponentHealth.disabled("hazelcast"))
        );

        HttpClient client = metricsVertx.createHttpClient();

        metricsVertx.deployVerticle(new MetricsVerticle(probeService), new DeploymentOptions().setConfig(org.dynabot.TestConfigs.withTestSecurity(config)))
                .compose(id -> client.request(HttpMethod.GET, metricsPort, "localhost", "/ready")
                        .compose(req -> req.send().compose(resp -> resp.body().map(b -> new Object[]{resp.statusCode(), b.toJsonObject()}))))
                .compose(readyUp -> {
                    testContext.verify(() -> {
                        assertEquals(200, readyUp[0]);
                        JsonObject json = (JsonObject) readyUp[1];
                        assertEquals("READY", json.getString("status"));
                        assertEquals("UP", json.getJsonObject("components").getJsonObject("redis").getString("status"));
                    });
                    // Now simulate Redis outage
                    redisUp.set(false);
                    return client.request(HttpMethod.GET, metricsPort, "localhost", "/ready")
                            .compose(req -> req.send().compose(resp -> resp.body().map(b -> new Object[]{resp.statusCode(), b.toJsonObject()})));
                })
                .compose(readyDown -> {
                    testContext.verify(() -> {
                        assertEquals(503, readyDown[0]);
                        JsonObject json = (JsonObject) readyDown[1];
                        assertEquals("DOWN", json.getString("status"));
                        assertEquals("DOWN", json.getJsonObject("components").getJsonObject("redis").getString("status"));
                    });
                    // /health must remain HTTP 200 UP as a liveness probe
                    return client.request(HttpMethod.GET, metricsPort, "localhost", "/health")
                            .compose(req -> req.send().compose(resp -> resp.body().map(b -> new Object[]{resp.statusCode(), b.toJsonObject()})));
                })
                .onComplete(testContext.succeeding(liveness -> testContext.verify(() -> {
                    assertEquals(200, liveness[0]);
                    assertEquals("UP", ((JsonObject) liveness[1]).getString("status"));
                    testContext.completeNow();
                })));

        assertTrue(testContext.awaitCompletion(10, TimeUnit.SECONDS));
    }

    @Test
    void testReadyEndpointReturns503ImmediatelyWhenDraining(VertxTestContext testContext) throws Throwable {
        PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        metricsVertx = Vertx.vertx(new VertxOptions()
                .setMetricsOptions(new MicrometerMetricsOptions()
                        .setPrometheusOptions(new VertxPrometheusOptions().setEnabled(true))
                        .setMicrometerRegistry(registry)
                        .setEnabled(true)));

        JsonObject config = new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("cluster", new JsonObject().put("enabled", false).put("node-name", "test-node"))
                        .put("redis", new JsonObject().put("enabled", false))
                        .put("kafka", new JsonObject().put("enabled", false))
                        .put("metrics", new JsonObject().put("enabled", true).put("port", metricsPort).put("path", "/metrics")));

        AppConfig appConfig = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(config));
        HealthProbeService probeService = new HealthProbeService(metricsVertx, appConfig, 1000L, 60_000L);
        HttpClient client = metricsVertx.createHttpClient();

        metricsVertx.deployVerticle(new MetricsVerticle(probeService),
                        new DeploymentOptions().setConfig(org.dynabot.TestConfigs.withTestSecurity(config)))
                .compose(id -> client.request(HttpMethod.GET, metricsPort, "localhost", "/ready")
                        .compose(req -> req.send().compose(resp -> resp.body().map(b -> new Object[]{resp.statusCode(), b.toJsonObject()}))))
                .compose(beforeDrain -> {
                    testContext.verify(() -> {
                        assertEquals(200, beforeDrain[0]);
                        assertEquals("READY", ((JsonObject) beforeDrain[1]).getString("status"));
                    });
                    probeService.markDraining();
                    return client.request(HttpMethod.GET, metricsPort, "localhost", "/ready")
                            .compose(req -> req.send().compose(resp -> resp.body().map(b -> new Object[]{resp.statusCode(), b.toJsonObject()})));
                })
                .compose(duringDrain -> {
                    testContext.verify(() -> {
                        assertEquals(503, duringDrain[0]);
                        JsonObject json = (JsonObject) duringDrain[1];
                        assertEquals("DRAINING", json.getString("status"));
                        assertEquals(Boolean.TRUE, json.getBoolean("draining"));
                    });
                    return client.request(HttpMethod.GET, metricsPort, "localhost", "/health")
                            .compose(req -> req.send().compose(resp -> resp.body().map(b -> new Object[]{resp.statusCode(), b.toJsonObject()})));
                })
                .onComplete(testContext.succeeding(liveness -> testContext.verify(() -> {
                    assertEquals(200, liveness[0]);
                    assertEquals("UP", ((JsonObject) liveness[1]).getString("status"));
                    testContext.completeNow();
                })));

        assertTrue(testContext.awaitCompletion(10, TimeUnit.SECONDS));
    }
}
