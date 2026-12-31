package org.dynabot.admin;

import io.vertx.core.DeploymentOptions;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Router;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.dynabot.config.AppConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(VertxExtension.class)
class AdminHttpRateLimiterAndLockoutTest {

    private static final String VALID_API_KEY = "throttle-test-api-key-0123456789abcd";

    @Test
    void rateLimiterReturns429WithRetryAfterIsolatesIpsAndNeverThrottlesHealth(
            Vertx vertx, VertxTestContext testContext) throws Throwable {
        JsonObject config = new JsonObject().put("dynamq", new JsonObject()
                .put("redis", new JsonObject().put("enabled", false))
                .put("kafka", new JsonObject().put("enabled", false))
                .put("admin", new JsonObject()
                        .put("port", 0)
                        .put("auth", new JsonObject()
                                .put("enabled", true)
                                .put("api-key", VALID_API_KEY))
                        .put("http-rate-limit", new JsonObject()
                                .put("enabled", true)
                                .put("max-requests", 3)
                                .put("window-seconds", 60)
                                .put("max-tracked-ips", 100)
                                .put("trusted-proxies", new JsonArray().add("127.0.0.1")))));

        AdminApiVerticle verticle = new AdminApiVerticle();
        HttpClient client = vertx.createHttpClient();

        vertx.deployVerticle(verticle, new DeploymentOptions().setConfig(config))
                .compose(depId -> {
                    int port = verticle.getActualPort();
                    // 1. First 3 requests from 198.51.100.10 succeed
                    return send(client, port, "/api/admin/health", VALID_API_KEY, "198.51.100.10")
                            .compose(r -> {
                                testContext.verify(() -> assertEquals(200, r.status));
                                return send(client, port, "/api/admin/health", VALID_API_KEY, "198.51.100.10");
                            })
                            .compose(r -> {
                                testContext.verify(() -> assertEquals(200, r.status));
                                return send(client, port, "/api/admin/health", VALID_API_KEY, "198.51.100.10");
                            })
                            .compose(r -> {
                                testContext.verify(() -> assertEquals(200, r.status));
                                // 2. 4th request from 198.51.100.10 -> 429 with Retry-After
                                return send(client, port, "/api/admin/health", VALID_API_KEY, "198.51.100.10");
                            })
                            .compose(r -> {
                                testContext.verify(() -> {
                                    assertEquals(429, r.status);
                                    assertNotNull(r.retryAfter);
                                    assertTrue(Long.parseLong(r.retryAfter) >= 1L);
                                    JsonObject json = new JsonObject(r.body);
                                    assertTrue(json.getBoolean("error"));
                                    assertEquals("RATE_LIMITED", json.getString("code"));
                                    assertFalse(r.body.contains(VALID_API_KEY));
                                });
                                // 3. Different IP 198.51.100.20 is unaffected
                                return send(client, port, "/api/admin/health", VALID_API_KEY, "198.51.100.20");
                            })
                            .compose(r -> {
                                testContext.verify(() -> assertEquals(200, r.status));
                                // 4. /health probe is NEVER throttled even from the rate-limited IP
                                Future<Void> healthBurst = Future.succeededFuture();
                                for (int i = 0; i < 6; i++) {
                                    healthBurst = healthBurst.compose(v ->
                                            send(client, port, "/health", null, "198.51.100.10")
                                                    .map(hr -> {
                                                        testContext.verify(() -> assertEquals(200, hr.status));
                                                        return null;
                                                    }));
                                }
                                return healthBurst;
                            })
                            .compose(v -> vertx.undeploy(depId));
                })
                .onComplete(testContext.succeedingThenComplete());

        assertTrue(testContext.awaitCompletion(10, TimeUnit.SECONDS));
    }

    @Test
    void rateLimiterIgnoresXForwardedForWhenPeerIsNotTrustedProxy(
            Vertx vertx, VertxTestContext testContext) throws Throwable {
        JsonObject config = new JsonObject().put("dynamq", new JsonObject()
                .put("redis", new JsonObject().put("enabled", false))
                .put("kafka", new JsonObject().put("enabled", false))
                .put("admin", new JsonObject()
                        .put("port", 0)
                        .put("auth", new JsonObject()
                                .put("enabled", true)
                                .put("api-key", VALID_API_KEY))
                        .put("http-rate-limit", new JsonObject()
                                .put("enabled", true)
                                .put("max-requests", 2)
                                .put("window-seconds", 60)
                                .put("trusted-proxies", new JsonArray()))));

        AdminApiVerticle verticle = new AdminApiVerticle();
        HttpClient client = vertx.createHttpClient();

        vertx.deployVerticle(verticle, new DeploymentOptions().setConfig(config))
                .compose(depId -> {
                    int port = verticle.getActualPort();
                    // Spoofed X-Forwarded-For values must be ignored; all count against 127.0.0.1
                    return send(client, port, "/api/admin/health", VALID_API_KEY, "10.0.0.1")
                            .compose(r -> {
                                testContext.verify(() -> assertEquals(200, r.status));
                                return send(client, port, "/api/admin/health", VALID_API_KEY, "10.0.0.2");
                            })
                            .compose(r -> {
                                testContext.verify(() -> assertEquals(200, r.status));
                                return send(client, port, "/api/admin/health", VALID_API_KEY, "10.0.0.3");
                            })
                            .compose(r -> {
                                testContext.verify(() -> assertEquals(429, r.status));
                                return vertx.undeploy(depId);
                            });
                })
                .onComplete(testContext.succeedingThenComplete());

        assertTrue(testContext.awaitCompletion(10, TimeUnit.SECONDS));
    }

    @Test
    void rateLimiterEnforcesMaxTrackedIpsAndEvictsExpiredEntries() {
        AtomicLong clock = new AtomicLong(1_000_000L);
        JsonObject raw = new JsonObject().put("dynamq", new JsonObject()
                .put("admin", new JsonObject()
                        .put("auth", new JsonObject().put("enabled", true).put("api-key", VALID_API_KEY))
                        .put("http-rate-limit", new JsonObject()
                                .put("enabled", true)
                                .put("max-requests", 5)
                                .put("window-seconds", 30)
                                .put("max-tracked-ips", 3))));
        AppConfig config = new AppConfig(raw, k -> null);
        AdminHttpRateLimiter limiter = new AdminHttpRateLimiter(null, config, clock::get);

        for (int i = 0; i < 10; i++) {
            clock.addAndGet(10);
            assertTrue(limiter.checkAndRecord("192.0.2." + i, clock.get()).allowed());
            assertTrue(limiter.getTrackedIpCount() <= 3, "Tracked IPs must not exceed maxTrackedIps cap");
        }

        // Advance past window and evict
        clock.addAndGet(31_000L);
        limiter.evictExpiredEntries();
        assertEquals(0, limiter.getTrackedIpCount());
    }

    @Test
    void authHandlerLocksOutRepeatedInvalidKeysIsolatesOtherIpsAndRecoversAfterExpiry(
            Vertx vertx, VertxTestContext testContext) throws Throwable {
        AtomicLong clock = new AtomicLong(5_000_000L);
        JsonObject raw = new JsonObject().put("dynamq", new JsonObject()
                .put("admin", new JsonObject()
                        .put("rate-limit", new JsonObject()
                                .put("trusted-proxies", new JsonArray().add("127.0.0.1")))
                        .put("auth", new JsonObject()
                                .put("enabled", true)
                                .put("api-key", VALID_API_KEY)
                                .put("lockout", new JsonObject()
                                        .put("enabled", true)
                                        .put("max-failures", 3)
                                        .put("failure-window-seconds", 300)
                                        .put("lockout-duration-seconds", 60)
                                        .put("max-lockout-duration-seconds", 300)
                                        .put("max-tracked-ips", 100)))));
        AppConfig config = new AppConfig(raw, k -> null);
        AdminAuthHandler authHandler = new AdminAuthHandler(vertx, config, clock::get);

        Router router = Router.router(vertx);
        router.route("/api/admin/*").handler(authHandler);
        router.get("/api/admin/ping").handler(ctx -> ctx.response().setStatusCode(200).end("pong"));

        HttpClient client = vertx.createHttpClient();
        String wrongKey = "attacker-wrong-key-secret-guess";

        vertx.createHttpServer(new HttpServerOptions().setPort(0).setHost("127.0.0.1"))
                .requestHandler(router)
                .listen()
                .compose((HttpServer server) -> {
                    int port = server.actualPort();
                    // 1. Attempts 1 & 2 -> 401
                    return send(client, port, "/api/admin/ping", wrongKey, "203.0.113.5")
                            .compose(r -> {
                                testContext.verify(() -> {
                                    assertEquals(401, r.status);
                                    assertFalse(r.body.contains(wrongKey));
                                    assertFalse(r.body.contains(VALID_API_KEY));
                                });
                                return send(client, port, "/api/admin/ping", wrongKey, "203.0.113.5");
                            })
                            .compose(r -> {
                                testContext.verify(() -> assertEquals(401, r.status));
                                // 2. Attempt 3 hits threshold -> 429 lockout with Retry-After
                                return send(client, port, "/api/admin/ping", wrongKey, "203.0.113.5");
                            })
                            .compose(r -> {
                                testContext.verify(() -> {
                                    assertEquals(429, r.status);
                                    assertEquals("60", r.retryAfter);
                                    JsonObject json = new JsonObject(r.body);
                                    assertEquals("AUTH_LOCKED_OUT", json.getString("code"));
                                    assertFalse(r.body.contains(wrongKey));
                                    assertFalse(r.body.contains(VALID_API_KEY));
                                });
                                // 3. Even a valid key from the locked-out IP is blocked while lockout is active
                                return send(client, port, "/api/admin/ping", VALID_API_KEY, "203.0.113.5");
                            })
                            .compose(r -> {
                                testContext.verify(() -> assertEquals(429, r.status));
                                // 4. Other IP remains unaffected
                                return send(client, port, "/api/admin/ping", VALID_API_KEY, "203.0.113.6");
                            })
                            .compose(r -> {
                                testContext.verify(() -> assertEquals(200, r.status));
                                // 5. Advance clock past 60s lockout -> valid key succeeds and resets failures
                                clock.addAndGet(61_000L);
                                return send(client, port, "/api/admin/ping", VALID_API_KEY, "203.0.113.5");
                            })
                            .compose(r -> {
                                testContext.verify(() -> {
                                    assertEquals(200, r.status);
                                    assertEquals("pong", r.body);
                                });
                                authHandler.stop();
                                return server.close();
                            });
                })
                .onComplete(testContext.succeedingThenComplete());

        assertTrue(testContext.awaitCompletion(10, TimeUnit.SECONDS));
    }

    private static Future<HttpResp> send(HttpClient client, int port, String path, String apiKey, String xff) {
        return client.request(HttpMethod.GET, port, "127.0.0.1", path)
                .compose(req -> {
                    if (apiKey != null) {
                        req.putHeader("X-API-Key", apiKey);
                    }
                    if (xff != null) {
                        req.putHeader("X-Forwarded-For", xff);
                    }
                    return req.send();
                })
                .compose(resp -> resp.body()
                        .map(b -> new HttpResp(resp.statusCode(), resp.getHeader("Retry-After"), b.toString())));
    }

    private record HttpResp(int status, String retryAfter, String body) {
    }
}
