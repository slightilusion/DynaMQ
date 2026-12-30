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
                    assertEquals(403, resp.statusCode());
                    testContext.completeNow();
                })));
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
