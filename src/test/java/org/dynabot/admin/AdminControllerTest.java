package org.dynabot.admin;

import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Router;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.dynabot.config.AppConfig;
import org.dynabot.session.RedisSessionManager;
import org.dynabot.testutil.FakeRedisSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(VertxExtension.class)
class AdminControllerTest {

    @Test
    void adminEndpointsUseScanAndScardAndPreserveSchemas(Vertx vertx, VertxTestContext testContext) throws Throwable {
        FakeRedisSupport.InMemoryRedis redis = new FakeRedisSupport.InMemoryRedis();
        redis.scanPageSize = 2; // force multi-page SCAN

        // Seed 3 sessions and subscriptions in exact Redis formats used by RedisSessionManager & SubscriptionManager
        for (int i = 1; i <= 3; i++) {
            String cid = "client-" + i;
            JsonObject sessionJson = new JsonObject()
                    .put("clientId", cid)
                    .put("username", "user-" + i)
                    .put("nodeId", "node-1")
                    .put("connectedAt", 1700000000000L);
            redis.api().set(List.of("dynamq:session:" + cid, sessionJson.encode()));
            redis.api().set(List.of("dynamq:connection:" + cid, "node-1"));
            redis.api().sadd(List.of(RedisSessionManager.ACTIVE_SESSIONS_KEY, cid));
            redis.api().sadd(List.of(RedisSessionManager.ACTIVE_CONNECTIONS_KEY, cid));

            JsonObject subsJson = new JsonObject()
                    .put("sensors/" + i + "/temp", 1)
                    .put("alerts/" + i, 0);
            redis.api().set(List.of("dynamq:subscriptions:" + cid, subsJson.encode()));
        }

        AppConfig config = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("redis", new JsonObject().put("enabled", true))
                        .put("cluster", new JsonObject().put("node-name", "node-1")))));

        AdminController controller = new AdminController(vertx, config, redis.api(), null);

        Router router = Router.router(vertx);
        router.get("/api/admin/clients").handler(controller::getClients);
        router.get("/api/admin/subscriptions").handler(controller::getSubscriptions);
        router.get("/api/admin/metrics/realtime").handler(controller::getRealtimeMetrics);
        router.get("/api/admin/dashboard").handler(controller::getDashboard);

        HttpServer server = vertx.createHttpServer().requestHandler(router);
        HttpClient httpClient = vertx.createHttpClient();

        server.listen(0, "127.0.0.1")
                .compose(s -> {
                    int port = s.actualPort();
                    return requestJson(httpClient, port, "/api/admin/clients?cursor=0&limit=2")
                            .compose(clientsJson -> {
                                testContext.verify(() -> {
                                    JsonArray clients = clientsJson.getJsonArray("clients");
                                    assertNotNull(clients);
                                    assertEquals(2, clients.size());
                                    assertNotNull(clients.getJsonObject(0).getString("clientId"));
                                    assertTrue(clientsJson.getBoolean("hasMore"),
                                            "First page of 2 out of 3 clients should have hasMore=true");
                                    assertNotEquals("0", clientsJson.getString("cursor"));
                                });
                                return requestJson(httpClient, port, "/api/admin/subscriptions?cursor=0&limit=2");
                            })
                            .compose(subsJson -> {
                                testContext.verify(() -> {
                                    JsonArray subs = subsJson.getJsonArray("subscriptions");
                                    assertNotNull(subs);
                                    assertTrue(subs.size() >= 1);
                                    JsonObject first = subs.getJsonObject(0);
                                    assertTrue(first.containsKey("clientId"));
                                    assertTrue(first.containsKey("topics"));
                                    assertTrue(subsJson.containsKey("cursor"));
                                    assertTrue(subsJson.containsKey("hasMore"));
                                });
                                return requestJson(httpClient, port, "/api/admin/metrics/realtime");
                            })
                            .compose(metricsJson -> {
                                testContext.verify(() -> {
                                    assertEquals(3L, metricsJson.getJsonObject("connections").getLong("active"));
                                    assertNotNull(metricsJson.getJsonObject("messages"));
                                    assertNotNull(metricsJson.getJsonObject("kafka"));
                                    assertTrue(metricsJson.containsKey("timestamp"));
                                });
                                return requestJson(httpClient, port, "/api/admin/dashboard");
                            })
                            .compose(dashboardJson -> {
                                testContext.verify(() -> {
                                    assertEquals(3, dashboardJson.getInteger("connectedClients"));
                                    assertTrue(redis.scanCallCount.get() >= 2, "Clients/Subscriptions must use SCAN");
                                    assertTrue(redis.scardCallCount.get() >= 2, "Metrics/Dashboard must use SCARD");
                                    assertFalse(redis.commandsExecuted.contains("keys"), "Must never call Redis KEYS");
                                });
                                return s.close();
                            });
                })
                .onComplete(testContext.succeedingThenComplete());

        assertTrue(testContext.awaitCompletion(5, TimeUnit.SECONDS));
    }

    private io.vertx.core.Future<JsonObject> requestJson(HttpClient client, int port, String uri) {
        return client.request(HttpMethod.GET, port, "127.0.0.1", uri)
                .compose(req -> req.send().compose(HttpClientResponse::body))
                .map(buf -> new JsonObject(buf.toString()));
    }
}
