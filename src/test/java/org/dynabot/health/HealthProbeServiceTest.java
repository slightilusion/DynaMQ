package org.dynabot.health;

import io.vertx.core.DeploymentOptions;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.json.JsonObject;
import io.vertx.core.net.NetServer;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.dynabot.admin.AdminApiVerticle;
import org.dynabot.config.AppConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.net.ServerSocket;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(VertxExtension.class)
class HealthProbeServiceTest {

    @Test
    void testNonBlockingKafkaTcpReachabilityProbe(Vertx vertx, VertxTestContext testContext) throws Throwable {
        NetServer mockKafkaServer = vertx.createNetServer();
        mockKafkaServer.connectHandler(socket -> {
            // accept and let probe close
        });

        mockKafkaServer.listen(0, "127.0.0.1")
                .compose(server -> {
                    int kafkaPort = server.actualPort();
                    JsonObject config = new JsonObject()
                            .put("dynamq", new JsonObject()
                                    .put("cluster", new JsonObject().put("enabled", false))
                                    .put("redis", new JsonObject().put("enabled", false))
                                    .put("kafka", new JsonObject()
                                            .put("enabled", true)
                                            .put("bootstrap-servers", "127.0.0.1:" + kafkaPort)));
                    AppConfig appConfig = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(config));
                    HealthProbeService service = new HealthProbeService(vertx, appConfig, 1000L, 0L);

                    return service.checkHealth()
                            .compose(upReport -> {
                                testContext.verify(() -> {
                                    assertTrue(upReport.isHealthy());
                                    assertEquals("UP", upReport.getKafka().getStatus());
                                });
                                // Stop mock Kafka server and re-probe
                                return server.close().compose(v -> service.checkHealth());
                            })
                            .onComplete(ar -> service.close());
                })
                .onComplete(testContext.succeeding(downReport -> testContext.verify(() -> {
                    assertFalse(downReport.isHealthy());
                    assertEquals("DOWN", downReport.getKafka().getStatus());
                    testContext.completeNow();
                })));

        assertTrue(testContext.awaitCompletion(10, TimeUnit.SECONDS));
    }

    @Test
    void testProbeTimeoutAndShortTtlCaching(Vertx vertx, VertxTestContext testContext) throws Throwable {
        JsonObject config = new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("cluster", new JsonObject().put("enabled", false))
                        .put("redis", new JsonObject().put("enabled", true))
                        .put("kafka", new JsonObject().put("enabled", false)));
        AppConfig appConfig = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(config));

        AtomicInteger probeCalls = new AtomicInteger(0);
        // Probe that never completes to verify bounded timeout
        HealthProbeService timeoutService = new HealthProbeService(
                vertx,
                appConfig,
                150L,
                5000L,
                () -> {
                    probeCalls.incrementAndGet();
                    return Promise.<HealthProbeService.ComponentHealth>promise().future();
                },
                null,
                null
        );

        long startMs = System.currentTimeMillis();
        timeoutService.checkHealth()
                .compose(report1 -> {
                    long elapsed = System.currentTimeMillis() - startMs;
                    testContext.verify(() -> {
                        assertFalse(report1.isHealthy());
                        assertEquals("DOWN", report1.getRedis().getStatus());
                        assertTrue(report1.getRedis().getError().contains("timed out"));
                        assertTrue(elapsed < 2000L, "Probe should complete promptly after timeout");
                        assertEquals(1, probeCalls.get());
                    });
                    // Second call within TTL should hit cache without calling probe again
                    return timeoutService.checkHealth();
                })
                .onComplete(testContext.succeeding(report2 -> testContext.verify(() -> {
                    assertFalse(report2.isHealthy());
                    assertEquals(1, probeCalls.get(), "Cached result should be returned within TTL");
                    timeoutService.close();
                    testContext.completeNow();
                })));

        assertTrue(testContext.awaitCompletion(10, TimeUnit.SECONDS));
    }

    @Test
    void testAdminEndpointsReturn503WhenDependenciesDown(Vertx vertx, VertxTestContext testContext) throws Throwable {
        int adminPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            adminPort = socket.getLocalPort();
        }

        JsonObject config = new JsonObject()
                .put("admin.port", adminPort)
                .put("dynamq", new JsonObject()
                        .put("cluster", new JsonObject().put("enabled", false).put("node-name", "admin-test-node"))
                        .put("redis", new JsonObject().put("enabled", true).put("connection-string", "redis://127.0.0.1:6399"))
                        .put("kafka", new JsonObject().put("enabled", true).put("bootstrap-servers", "127.0.0.1:19092"))
                        .put("admin", new JsonObject()
                                .put("port", adminPort)
                                .put("auth", new JsonObject().put("enabled", false))));
        AppConfig appConfig = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(config));

        AtomicBoolean redisUp = new AtomicBoolean(true);
        AtomicBoolean kafkaUp = new AtomicBoolean(true);

        HealthProbeService probeService = new HealthProbeService(
                vertx,
                appConfig,
                1000L,
                0L,
                () -> Future.succeededFuture(redisUp.get()
                        ? HealthProbeService.ComponentHealth.up("redis")
                        : HealthProbeService.ComponentHealth.down("redis", "redis down")),
                () -> Future.succeededFuture(kafkaUp.get()
                        ? HealthProbeService.ComponentHealth.up("kafka")
                        : HealthProbeService.ComponentHealth.down("kafka", "kafka unreachable")),
                () -> Future.succeededFuture(HealthProbeService.ComponentHealth.disabled("hazelcast"))
        );

        HttpClient client = vertx.createHttpClient();

        vertx.deployVerticle(new AdminApiVerticle(probeService), new DeploymentOptions().setConfig(org.dynabot.TestConfigs.withTestSecurity(config)))
                // 1. All UP -> 200
                .compose(id -> client.request(HttpMethod.GET, adminPort, "localhost", "/api/admin/health")
                        .compose(req -> req.send().compose(resp -> resp.body().map(b -> new Object[]{resp.statusCode(), b.toJsonObject()}))))
                .compose(res -> {
                    testContext.verify(() -> {
                        assertEquals(200, res[0]);
                        assertEquals("UP", ((JsonObject) res[1]).getString("status"));
                    });
                    // 2. Kafka DOWN -> /health, /api/admin/health, /api/admin/kafka/status all return 503
                    kafkaUp.set(false);
                    return client.request(HttpMethod.GET, adminPort, "localhost", "/health")
                            .compose(req -> req.send().compose(resp -> resp.body().map(b -> new Object[]{resp.statusCode(), b.toJsonObject()})));
                })
                .compose(res -> {
                    testContext.verify(() -> {
                        assertEquals(503, res[0]);
                        JsonObject json = (JsonObject) res[1];
                        assertEquals("DOWN", json.getString("status"));
                        assertEquals("DOWN", json.getJsonObject("components").getJsonObject("kafka").getString("status"));
                    });
                    return client.request(HttpMethod.GET, adminPort, "localhost", "/api/admin/kafka/status")
                            .compose(req -> req.send().compose(resp -> resp.body().map(b -> new Object[]{resp.statusCode(), b.toJsonObject()})));
                })
                .compose(res -> {
                    testContext.verify(() -> {
                        assertEquals(503, res[0]);
                        JsonObject json = (JsonObject) res[1];
                        assertEquals("DOWN", json.getString("status"));
                        assertFalse(json.getBoolean("connected"));
                    });
                    // 3. Redis DOWN, Kafka UP -> /api/admin/health returns 503, /api/admin/kafka/status returns 200
                    kafkaUp.set(true);
                    redisUp.set(false);
                    return client.request(HttpMethod.GET, adminPort, "localhost", "/api/admin/health")
                            .compose(req -> req.send().compose(resp -> resp.body().map(b -> new Object[]{resp.statusCode(), b.toJsonObject()})));
                })
                .onComplete(testContext.succeeding(res -> testContext.verify(() -> {
                    assertEquals(503, res[0]);
                    JsonObject json = (JsonObject) res[1];
                    assertEquals("DOWN", json.getString("status"));
                    assertEquals("DOWN", json.getJsonObject("components").getJsonObject("redis").getString("status"));
                    probeService.close();
                    testContext.completeNow();
                })));

        assertTrue(testContext.awaitCompletion(10, TimeUnit.SECONDS));
    }

    @Test
    void testMarkDrainingImmediatelyBypassesHealthyCache(Vertx vertx, VertxTestContext testContext) throws Throwable {
        JsonObject config = new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("cluster", new JsonObject().put("enabled", false))
                        .put("redis", new JsonObject().put("enabled", true))
                        .put("kafka", new JsonObject().put("enabled", false)));
        AppConfig appConfig = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(config));

        AtomicInteger probeCalls = new AtomicInteger(0);
        HealthProbeService service = new HealthProbeService(
                vertx,
                appConfig,
                1000L,
                60_000L, // long cache TTL to prove markDraining bypasses cache immediately
                () -> {
                    probeCalls.incrementAndGet();
                    return Future.succeededFuture(HealthProbeService.ComponentHealth.up("redis"));
                },
                null,
                null);

        service.checkHealth()
                .compose(upReport -> {
                    testContext.verify(() -> {
                        assertTrue(upReport.isHealthy());
                        assertFalse(upReport.isDraining());
                        assertEquals(1, probeCalls.get());
                    });
                    service.markDraining();
                    assertTrue(service.isDraining());
                    return service.checkHealth();
                })
                .onComplete(testContext.succeeding(drainingReport -> testContext.verify(() -> {
                    assertFalse(drainingReport.isHealthy(), "Draining report must be unhealthy");
                    assertTrue(drainingReport.isDraining(), "Draining report must flag draining=true");
                    JsonObject json = drainingReport.toJson("READY", null);
                    assertEquals("DRAINING", json.getString("status"));
                    assertEquals(Boolean.TRUE, json.getBoolean("draining"));
                    assertEquals(1, probeCalls.get(), "Draining check must not invoke dependency probes");
                    service.close();
                    testContext.completeNow();
                })));

        assertTrue(testContext.awaitCompletion(5, TimeUnit.SECONDS));
    }
}
