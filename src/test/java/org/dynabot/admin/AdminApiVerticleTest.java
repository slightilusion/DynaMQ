package org.dynabot.admin;

import io.vertx.core.DeploymentOptions;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(VertxExtension.class)
class AdminApiVerticleTest {

    private static final String API_KEY = "verticle-test-secret-key";

    private JsonObject buildConfig(JsonArray allowedOrigins, long maxBodySize) {
        return new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("admin", new JsonObject()
                                .put("port", 0)
                                .put("max-body-size", maxBodySize)
                                .put("cors", new JsonObject()
                                        .put("allowed-origins", allowedOrigins))
                                .put("auth", new JsonObject()
                                        .put("enabled", true)
                                        .put("api-key", API_KEY))));
    }

    @Test
    void enforcesCorsAllowlistAndRejectsUnlistedOrigins(Vertx vertx, VertxTestContext testContext) {
        AdminApiVerticle verticle = new AdminApiVerticle();
        JsonObject config = buildConfig(new JsonArray().add("https://admin.example.com"), 1024L);

        vertx.deployVerticle(verticle, new DeploymentOptions().setConfig(config))
                .compose(id -> {
                    int port = verticle.getActualPort();
                    HttpClient client = vertx.createHttpClient();

                    // Allowed origin should receive matching Access-Control-Allow-Origin
                    return client.request(HttpMethod.GET, port, "127.0.0.1", "/health")
                            .compose(req -> req.putHeader("Origin", "https://admin.example.com").send())
                            .compose(resp -> {
                                testContext.verify(() -> {
                                    assertEquals(200, resp.statusCode());
                                    assertEquals("https://admin.example.com",
                                            resp.getHeader("Access-Control-Allow-Origin"));
                                });
                                // Disallowed origin must NOT receive Access-Control-Allow-Origin
                                return client.request(HttpMethod.GET, port, "127.0.0.1", "/health")
                                        .compose(req -> req.putHeader("Origin", "https://evil.example.com").send());
                            })
                            .map(resp -> {
                                testContext.verify(() -> {
                                    String allowOrigin = resp.getHeader("Access-Control-Allow-Origin");
                                    assertNull(allowOrigin);
                                    assertNotEquals("*", allowOrigin);
                                });
                                return null;
                            });
                })
                .onComplete(testContext.succeedingThenComplete());
    }

    @Test
    void rejectsAllCrossOriginRequestsWhenAllowlistIsEmpty(Vertx vertx, VertxTestContext testContext) {
        AdminApiVerticle verticle = new AdminApiVerticle();
        JsonObject config = buildConfig(new JsonArray(), 1024L);

        vertx.deployVerticle(verticle, new DeploymentOptions().setConfig(config))
                .compose(id -> {
                    int port = verticle.getActualPort();
                    HttpClient client = vertx.createHttpClient();
                    return client.request(HttpMethod.GET, port, "127.0.0.1", "/health")
                            .compose(req -> req.putHeader("Origin", "https://admin.example.com").send());
                })
                .onComplete(testContext.succeeding(resp -> testContext.verify(() -> {
                    assertNull(resp.getHeader("Access-Control-Allow-Origin"));
                    testContext.completeNow();
                })));
    }

    @Test
    void enforcesConfiguredBodySizeLimit(Vertx vertx, VertxTestContext testContext) {
        AdminApiVerticle verticle = new AdminApiVerticle();
        JsonObject config = buildConfig(new JsonArray().add("https://admin.example.com"), 64L);

        vertx.deployVerticle(verticle, new DeploymentOptions().setConfig(config))
                .compose(id -> {
                    int port = verticle.getActualPort();
                    HttpClient client = vertx.createHttpClient();
                    String oversizedPayload = "{\"data\":\"" + "A".repeat(256) + "\"}";

                    return client.request(HttpMethod.POST, port, "127.0.0.1", "/api/admin/acl/rules")
                            .compose(req -> req
                                    .putHeader("X-API-Key", API_KEY)
                                    .putHeader("Content-Type", "application/json")
                                    .send(Buffer.buffer(oversizedPayload)));
                })
                .onComplete(testContext.succeeding(resp -> testContext.verify(() -> {
                    assertEquals(413, resp.statusCode());
                    testContext.completeNow();
                })));
    }

    @Test
    void rejectsQueryStringApiKeyOnAdminRoutes(Vertx vertx, VertxTestContext testContext) {
        AdminApiVerticle verticle = new AdminApiVerticle();
        JsonObject config = buildConfig(new JsonArray().add("https://admin.example.com"), 1024L);

        vertx.deployVerticle(verticle, new DeploymentOptions().setConfig(config))
                .compose(id -> {
                    int port = verticle.getActualPort();
                    HttpClient client = vertx.createHttpClient();
                    return client.request(HttpMethod.GET, port, "127.0.0.1", "/api/admin/health?api-key=" + API_KEY)
                            .compose(req -> req.send());
                })
                .onComplete(testContext.succeeding(resp -> testContext.verify(() -> {
                    assertEquals(401, resp.statusCode());
                    testContext.completeNow();
                })));
    }
}
