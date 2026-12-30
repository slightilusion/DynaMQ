package org.dynabot.admin;

import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Router;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.dynabot.config.AppConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(VertxExtension.class)
class AdminAuthHandlerTest {

    private static final String VALID_API_KEY = "test-admin-api-key-0123456789abcdef";

    private HttpServer server;
    private int port;

    @BeforeEach
    void setUp(Vertx vertx, VertxTestContext testContext) {
        JsonObject rawConfig = new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("admin", new JsonObject()
                                .put("auth", new JsonObject()
                                        .put("enabled", true)
                                        .put("api-key", VALID_API_KEY))));
        AppConfig appConfig = new AppConfig(rawConfig, k -> null);

        Router router = Router.router(vertx);
        router.route("/api/admin/*").handler(new AdminAuthHandler(appConfig));
        router.get("/api/admin/ping").handler(ctx -> ctx.response().setStatusCode(200).end("pong"));

        vertx.createHttpServer(new HttpServerOptions().setPort(0).setHost("127.0.0.1"))
                .requestHandler(router)
                .listen()
                .onComplete(testContext.succeeding(s -> {
                    this.server = s;
                    this.port = s.actualPort();
                    testContext.completeNow();
                }));
    }

    @AfterEach
    void tearDown(VertxTestContext testContext) {
        if (server != null) {
            server.close().onComplete(ar -> testContext.completeNow());
        } else {
            testContext.completeNow();
        }
    }

    @Test
    void acceptsValidXApiKeyHeader(Vertx vertx, VertxTestContext testContext) {
        HttpClient client = vertx.createHttpClient();
        client.request(HttpMethod.GET, port, "127.0.0.1", "/api/admin/ping")
                .compose(req -> req.putHeader("X-API-Key", VALID_API_KEY).send())
                .compose(resp -> resp.body().map(body -> {
                    testContext.verify(() -> {
                        assertEquals(200, resp.statusCode());
                        assertEquals("pong", body.toString());
                    });
                    return null;
                }))
                .onComplete(testContext.succeedingThenComplete());
    }

    @Test
    void rejectsInvalidXApiKeyHeader(Vertx vertx, VertxTestContext testContext) {
        HttpClient client = vertx.createHttpClient();
        client.request(HttpMethod.GET, port, "127.0.0.1", "/api/admin/ping")
                .compose(req -> req.putHeader("X-API-Key", "wrong-api-key").send())
                .onComplete(testContext.succeeding(resp -> testContext.verify(() -> {
                    assertEquals(401, resp.statusCode());
                    testContext.completeNow();
                })));
    }

    @Test
    void enforcesRbacRolesAndAttachesActorMetadata(Vertx vertx, VertxTestContext testContext) {
        String adminKey = "rbac-admin-secret-123-0123456789abcd";
        String viewerKey = "rbac-viewer-secret-456-0123456789abc";
        JsonObject rawConfig = new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("admin", new JsonObject()
                                .put("auth", new JsonObject()
                                        .put("enabled", true)
                                        .put("keys", new io.vertx.core.json.JsonArray()
                                                .add(new JsonObject().put("name", "alice-admin").put("key", adminKey).put("role", "ADMIN"))
                                                .add(new JsonObject().put("name", "bob-viewer").put("key", viewerKey).put("role", "VIEWER"))))));
        AppConfig rbacConfig = new AppConfig(rawConfig, k -> null);

        Router router = Router.router(vertx);
        router.route("/api/admin/*").handler(new AdminAuthHandler(rbacConfig));
        router.route("/api/admin/resource").handler(ctx -> ctx.response()
                .setStatusCode(200)
                .putHeader("Content-Type", "application/json")
                .end(new JsonObject()
                        .put("actor", (String) ctx.get(AdminAuthHandler.CTX_ACTOR_NAME))
                        .put("role", (String) ctx.get(AdminAuthHandler.CTX_ACTOR_ROLE))
                        .encode()));

        vertx.createHttpServer(new HttpServerOptions().setPort(0).setHost("127.0.0.1"))
                .requestHandler(router)
                .listen()
                .compose(rbacServer -> {
                    int rbacPort = rbacServer.actualPort();
                    HttpClient client = vertx.createHttpClient();
                    return client.request(HttpMethod.GET, rbacPort, "127.0.0.1", "/api/admin/resource")
                            .compose(req -> req.putHeader("X-API-Key", viewerKey).send())
                            .compose(resp -> resp.body().map(b -> {
                                testContext.verify(() -> {
                                    assertEquals(200, resp.statusCode());
                                    JsonObject json = new JsonObject(b.toString());
                                    assertEquals("bob-viewer", json.getString("actor"));
                                    assertEquals("VIEWER", json.getString("role"));
                                });
                                return null;
                            }))
                            .compose(v -> client.request(HttpMethod.HEAD, rbacPort, "127.0.0.1", "/api/admin/resource")
                                    .compose(req -> req.putHeader("X-API-Key", viewerKey).send()))
                            .compose(resp -> {
                                testContext.verify(() -> assertEquals(200, resp.statusCode()));
                                return client.request(HttpMethod.OPTIONS, rbacPort, "127.0.0.1", "/api/admin/resource")
                                        .compose(req -> req.putHeader("X-API-Key", viewerKey).send());
                            })
                            .compose(resp -> {
                                testContext.verify(() -> assertEquals(200, resp.statusCode()));
                                return client.request(HttpMethod.POST, rbacPort, "127.0.0.1", "/api/admin/resource")
                                        .compose(req -> req.putHeader("X-API-Key", viewerKey).send())
                                        .compose(r -> r.body().map(b -> {
                                            testContext.verify(() -> {
                                                assertEquals(403, r.statusCode());
                                                JsonObject json = new JsonObject(b.toString());
                                                assertTrue(json.getBoolean("error"));
                                                assertEquals("FORBIDDEN", json.getString("code"));
                                                assertFalse(b.toString().contains(viewerKey));
                                            });
                                            return null;
                                        }));
                            })
                            .compose(v -> client.request(HttpMethod.PUT, rbacPort, "127.0.0.1", "/api/admin/resource")
                                    .compose(req -> req.putHeader("X-API-Key", viewerKey).send()))
                            .compose(resp -> {
                                testContext.verify(() -> assertEquals(403, resp.statusCode()));
                                return client.request(HttpMethod.DELETE, rbacPort, "127.0.0.1", "/api/admin/resource")
                                        .compose(req -> req.putHeader("X-API-Key", viewerKey).send());
                            })
                            .compose(resp -> {
                                testContext.verify(() -> assertEquals(403, resp.statusCode()));
                                return client.request(HttpMethod.DELETE, rbacPort, "127.0.0.1", "/api/admin/resource")
                                        .compose(req -> req.putHeader("X-API-Key", adminKey).send())
                                        .compose(r -> r.body().map(b -> {
                                            testContext.verify(() -> {
                                                assertEquals(200, r.statusCode());
                                                JsonObject json = new JsonObject(b.toString());
                                                assertEquals("alice-admin", json.getString("actor"));
                                                assertEquals("ADMIN", json.getString("role"));
                                            });
                                            return null;
                                        }));
                            })
                            .compose(v -> rbacServer.close());
                })
                .onComplete(testContext.succeedingThenComplete());
    }

    @Test
    void rejectsMissingApiKeyHeader(Vertx vertx, VertxTestContext testContext) {
        HttpClient client = vertx.createHttpClient();
        client.request(HttpMethod.GET, port, "127.0.0.1", "/api/admin/ping")
                .compose(req -> req.send())
                .onComplete(testContext.succeeding(resp -> testContext.verify(() -> {
                    assertEquals(401, resp.statusCode());
                    testContext.completeNow();
                })));
    }

    @Test
    void rejectsApiKeyPassedViaQueryParameter(Vertx vertx, VertxTestContext testContext) {
        HttpClient client = vertx.createHttpClient();
        client.request(HttpMethod.GET, port, "127.0.0.1", "/api/admin/ping?api-key=" + VALID_API_KEY)
                .compose(req -> req.send())
                .onComplete(testContext.succeeding(resp -> testContext.verify(() -> {
                    assertEquals(401, resp.statusCode());
                    testContext.completeNow();
                })));
    }

    @Test
    void constantTimeMatchHandlesEqualDifferentAndEmptyInputs() {
        assertTrue(AdminAuthHandler.isApiKeyMatch("secret-key", "secret-key"));
        assertFalse(AdminAuthHandler.isApiKeyMatch("secret-key", "secret-kez"));
        assertFalse(AdminAuthHandler.isApiKeyMatch("secret-key", "secret-key-extra"));
        assertFalse(AdminAuthHandler.isApiKeyMatch("", ""));
        assertFalse(AdminAuthHandler.isApiKeyMatch(null, "secret-key"));
        assertFalse(AdminAuthHandler.isApiKeyMatch("secret-key", null));
    }
}
