package org.dynabot.admin;

import io.vertx.core.DeploymentOptions;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.net.ServerSocket;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(VertxExtension.class)
class AdminApiVerticleTest {

    private static final String API_KEY = "test-admin-api-key";
    private int adminPort;
    private HttpClient httpClient;

    @BeforeEach
    void setUp(Vertx vertx, VertxTestContext testContext) throws Exception {
        adminPort = findFreePort();
        int unusedRedisPort = findFreePort();
        httpClient = vertx.createHttpClient();

        JsonObject config = new JsonObject().put("dynamq", new JsonObject()
                .put("admin", new JsonObject()
                        .put("port", adminPort)
                        .put("auth", new JsonObject()
                                .put("enabled", true)
                                .put("api-key", API_KEY)))
                .put("redis", new JsonObject()
                        .put("enabled", false)
                        .put("connection-string", "redis://127.0.0.1:" + unusedRedisPort))
                .put("kafka", new JsonObject()
                        .put("enabled", false)
                        .put("bootstrap-servers", "localhost:9092")
                        .put("topic-prefix", "dynamq.")));

        vertx.deployVerticle(new AdminApiVerticle(), new DeploymentOptions().setConfig(config))
                .onComplete(testContext.succeedingThenComplete());
    }

    @Test
    void healthEndpointIsAccessibleWithoutAuth(VertxTestContext testContext) {
        sendRequest(HttpMethod.GET, "/health", null, null)
                .onComplete(testContext.succeeding(resp -> testContext.verify(() -> {
                    assertEquals(200, resp.statusCode);
                    assertEquals("UP", new JsonObject(resp.body).getString("status"));
                    testContext.completeNow();
                })));
    }

    @Test
    void enforcesApiKeyAuthenticationOnAdminRoutes(VertxTestContext testContext) {
        sendRequest(HttpMethod.GET, "/api/admin/kafka/config", null, null)
                .compose(missingKey -> {
                    assertEquals(401, missingKey.statusCode);
                    assertTrue(new JsonObject(missingKey.body).getBoolean("error"));
                    return sendRequest(HttpMethod.GET, "/api/admin/kafka/config", "wrong-key", null);
                })
                .compose(wrongKey -> {
                    assertEquals(403, wrongKey.statusCode);
                    assertTrue(new JsonObject(wrongKey.body).getBoolean("error"));
                    return sendRequest(HttpMethod.GET, "/api/admin/kafka/config?api-key=" + API_KEY, null, null);
                })
                .onComplete(testContext.succeeding(queryParamOk -> testContext.verify(() -> {
                    assertEquals(200, queryParamOk.statusCode);
                    JsonObject json = new JsonObject(queryParamOk.body);
                    assertEquals("localhost:9092", json.getString("bootstrapServers"));
                    assertFalse(json.getBoolean("enabled"));
                    testContext.completeNow();
                })));
    }

    @Test
    void supportsDataRoutesCrudAndToggle(VertxTestContext testContext) {
        JsonObject createPayload = new JsonObject()
                .put("mqttTopicPattern", "sensors/+/temp")
                .put("kafkaTopic", "iot-temperature")
                .put("enabled", true)
                .put("transformType", "JSON_WRAP")
                .put("description", "Temperature telemetry");

        sendRequest(HttpMethod.POST, "/api/admin/routes", API_KEY, createPayload)
                .compose(created -> {
                    assertEquals(200, created.statusCode);
                    JsonObject createdJson = new JsonObject(created.body);
                    assertTrue(createdJson.getBoolean("success"));
                    String routeId = createdJson.getJsonObject("route").getString("id");
                    assertNotNull(routeId);

                    return sendRequest(HttpMethod.GET, "/api/admin/routes", API_KEY, null)
                            .compose(listed -> {
                                assertEquals(200, listed.statusCode);
                                JsonObject listJson = new JsonObject(listed.body);
                                assertEquals(1, listJson.getInteger("total"));
                                assertEquals(1, listJson.getInteger("enabled"));
                                return sendRequest(HttpMethod.PUT, "/api/admin/routes/" + routeId + "/toggle", API_KEY, null);
                            })
                            .compose(toggled -> {
                                assertEquals(200, toggled.statusCode);
                                assertFalse(new JsonObject(toggled.body).getJsonObject("route").getBoolean("enabled"));
                                JsonObject updatePayload = new JsonObject().put("description", "Updated description");
                                return sendRequest(HttpMethod.PUT, "/api/admin/routes/" + routeId, API_KEY, updatePayload);
                            })
                            .compose(updated -> {
                                assertEquals(200, updated.statusCode);
                                assertEquals("Updated description",
                                        new JsonObject(updated.body).getJsonObject("route").getString("description"));
                                return sendRequest(HttpMethod.DELETE, "/api/admin/routes/" + routeId, API_KEY, null);
                            })
                            .compose(deleted -> {
                                assertEquals(200, deleted.statusCode);
                                assertTrue(new JsonObject(deleted.body).getBoolean("success"));
                                return sendRequest(HttpMethod.DELETE, "/api/admin/routes/" + routeId, API_KEY, null);
                            });
                })
                .onComplete(testContext.succeeding(notFound -> testContext.verify(() -> {
                    assertEquals(404, notFound.statusCode);
                    assertTrue(new JsonObject(notFound.body).getBoolean("error"));
                    testContext.completeNow();
                })));
    }

    @Test
    void returnsKafkaStatusRealtimeMetricsFallbackAndComponentHealth(VertxTestContext testContext) {
        sendRequest(HttpMethod.GET, "/api/admin/kafka/status", API_KEY, null)
                .compose(kafkaStatus -> {
                    assertEquals(200, kafkaStatus.statusCode);
                    JsonObject json = new JsonObject(kafkaStatus.body);
                    assertFalse(json.getBoolean("connected"));
                    assertEquals(0, json.getInteger("routeCount"));
                    return sendRequest(HttpMethod.GET, "/api/admin/metrics/realtime", API_KEY, null);
                })
                .compose(metrics -> {
                    assertEquals(200, metrics.statusCode);
                    JsonObject json = new JsonObject(metrics.body);
                    assertNotNull(json.getJsonObject("connections"));
                    assertNotNull(json.getJsonObject("messages"));
                    assertNotNull(json.getJsonObject("memory"));
                    return sendRequest(HttpMethod.GET, "/api/admin/health", API_KEY, null);
                })
                .onComplete(testContext.succeeding(health -> testContext.verify(() -> {
                    assertEquals(200, health.statusCode);
                    JsonObject json = new JsonObject(health.body);
                    assertEquals("UP", json.getString("status"));
                    assertEquals("DOWN", json.getJsonObject("components").getJsonObject("redis").getString("status"));
                    assertEquals("DISABLED", json.getJsonObject("components").getJsonObject("kafka").getString("status"));
                    testContext.completeNow();
                })));
    }

    private Future<ResponseData> sendRequest(HttpMethod method, String path, String apiKey, JsonObject body) {
        return httpClient.request(method, adminPort, "127.0.0.1", path)
                .compose(req -> {
                    if (apiKey != null) {
                        req.putHeader("X-API-Key", apiKey);
                    }
                    if (body != null) {
                        req.putHeader("Content-Type", "application/json");
                        return req.send(Buffer.buffer(body.encode()));
                    }
                    return req.send();
                })
                .compose((HttpClientResponse resp) -> resp.body()
                        .map(buf -> new ResponseData(resp.statusCode(), buf.toString())));
    }

    private static int findFreePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private record ResponseData(int statusCode, String body) {
    }
}
