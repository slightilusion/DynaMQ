package org.dynabot.admin;

import io.vertx.core.DeploymentOptions;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.json.JsonArray;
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

    private static final String API_KEY = "verticle-test-secret-key-0123456789ab";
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

    private JsonObject buildConfig(JsonArray allowedOrigins, long maxBodySize) {
        return new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("redis", new JsonObject().put("enabled", false))
                        .put("kafka", new JsonObject().put("enabled", false))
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
                    return client.request(HttpMethod.GET, port, "127.0.0.1", "/api/admin/metrics/realtime")
                            .compose(req -> req
                                    .putHeader("Origin", "https://example.invalid")
                                    .putHeader("X-API-Key", API_KEY)
                                    .send())
                            .compose(resp -> {
                                testContext.verify(() -> {
                                    assertNull(resp.getHeader("Access-Control-Allow-Origin"));
                                    assertNotEquals("*", resp.getHeader("Access-Control-Allow-Origin"));
                                });
                                return client.request(HttpMethod.OPTIONS, port, "127.0.0.1", "/api/admin/clients/test-client")
                                        .compose(req -> req
                                                .putHeader("Origin", "https://example.invalid")
                                                .putHeader("Access-Control-Request-Method", "DELETE")
                                                .putHeader("Access-Control-Request-Headers", "X-API-Key")
                                                .send());
                            });
                })
                .onComplete(testContext.succeeding(resp -> testContext.verify(() -> {
                    assertNull(resp.getHeader("Access-Control-Allow-Origin"));
                    assertNotEquals("*", resp.getHeader("Access-Control-Allow-Origin"));
                    testContext.completeNow();
                })));
    }

    @Test
    void preflightOptionsFromUntrustedOriginNeverReturnsWildcardWhenAllowlistConfigured(
            Vertx vertx, VertxTestContext testContext) {
        AdminApiVerticle verticle = new AdminApiVerticle();
        JsonObject config = buildConfig(new JsonArray().add("https://admin.example.com"), 1024L);

        vertx.deployVerticle(verticle, new DeploymentOptions().setConfig(config))
                .compose(id -> {
                    int port = verticle.getActualPort();
                    HttpClient client = vertx.createHttpClient();
                    return client.request(HttpMethod.OPTIONS, port, "127.0.0.1", "/api/admin/clients/test-client")
                            .compose(req -> req
                                    .putHeader("Origin", "https://example.invalid")
                                    .putHeader("Access-Control-Request-Method", "DELETE")
                                    .putHeader("Access-Control-Request-Headers", "X-API-Key")
                                    .send())
                            .compose(resp -> {
                                testContext.verify(() -> {
                                    assertNull(resp.getHeader("Access-Control-Allow-Origin"));
                                    assertNotEquals("*", resp.getHeader("Access-Control-Allow-Origin"));
                                });
                                return client.request(HttpMethod.GET, port, "127.0.0.1", "/api/admin/metrics/realtime")
                                        .compose(req -> req
                                                .putHeader("Origin", "https://example.invalid")
                                                .putHeader("X-API-Key", API_KEY)
                                                .send());
                            });
                })
                .onComplete(testContext.succeeding(resp -> testContext.verify(() -> {
                    assertNull(resp.getHeader("Access-Control-Allow-Origin"));
                    assertNotEquals("*", resp.getHeader("Access-Control-Allow-Origin"));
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
                    assertEquals(401, wrongKey.statusCode);
                    assertTrue(new JsonObject(wrongKey.body).getBoolean("error"));
                    return sendRequest(HttpMethod.GET, "/api/admin/kafka/config", API_KEY, null);
                })
                .onComplete(testContext.succeeding(validKey -> testContext.verify(() -> {
                    assertEquals(200, validKey.statusCode);
                    JsonObject json = new JsonObject(validKey.body);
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
    void auditMiddlewareRecordsMutatingCallsAndExcludesSecretsAndEnforcesBounds(Vertx vertx, VertxTestContext testContext) {
        String adminKey = "audit-admin-secret-999-0123456789abc";
        String viewerKey = "audit-viewer-secret-888-0123456789ab";
        JsonObject config = new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("redis", new JsonObject().put("enabled", false))
                        .put("kafka", new JsonObject().put("enabled", false))
                        .put("admin", new JsonObject()
                                .put("port", 0)
                                .put("audit", new JsonObject().put("max-entries", 3))
                                .put("auth", new JsonObject()
                                        .put("enabled", true)
                                        .put("keys", new JsonArray()
                                                .add(new JsonObject().put("name", "sec-admin").put("key", adminKey).put("role", "ADMIN"))
                                                .add(new JsonObject().put("name", "sec-viewer").put("key", viewerKey).put("role", "VIEWER"))))));

        AdminApiVerticle verticle = new AdminApiVerticle();
        vertx.deployVerticle(verticle, new DeploymentOptions().setConfig(config))
                .compose(id -> {
                    int port = verticle.getActualPort();
                    HttpClient client = vertx.createHttpClient();
                    JsonObject routeBody = new JsonObject()
                            .put("mqttTopicPattern", "devices/+/telemetry")
                            .put("kafkaTopic", "iot-events")
                            .put("description", "super-secret-password-should-not-leak");

                    // 1. GET request should NOT be audited
                    return sendToPort(client, port, HttpMethod.GET, "/api/admin/routes", viewerKey, null)
                            .compose(r -> {
                                testContext.verify(() -> assertEquals(200, r.statusCode));
                                // 2. VIEWER POST -> 403 DENIED (audited #1)
                                return sendToPort(client, port, HttpMethod.POST, "/api/admin/routes", viewerKey, routeBody);
                            })
                            .compose(r -> {
                                testContext.verify(() -> assertEquals(403, r.statusCode));
                                // 3. ADMIN POST -> 200 SUCCESS (audited #2)
                                return sendToPort(client, port, HttpMethod.POST, "/api/admin/routes", adminKey, routeBody);
                            })
                            .compose(created -> {
                                testContext.verify(() -> assertEquals(200, created.statusCode));
                                String routeId = new JsonObject(created.body).getJsonObject("route").getString("id");
                                // 4. ADMIN PUT toggle -> 200 SUCCESS (audited #3)
                                return sendToPort(client, port, HttpMethod.PUT, "/api/admin/routes/" + routeId + "/toggle", adminKey, null)
                                        .compose(toggled -> {
                                            testContext.verify(() -> assertEquals(200, toggled.statusCode));
                                            // 5. ADMIN DELETE -> 200 SUCCESS (audited #4 -> evicts #1 since max-entries=3)
                                            return sendToPort(client, port, HttpMethod.DELETE, "/api/admin/routes/" + routeId, adminKey, null);
                                        });
                            })
                            .compose(deleted -> {
                                testContext.verify(() -> assertEquals(200, deleted.statusCode));
                                return sendToPort(client, port, HttpMethod.GET, "/api/admin/audit?cursor=0&limit=2", viewerKey, null);
                            })
                            .compose(page1 -> {
                                testContext.verify(() -> {
                                    assertEquals(200, page1.statusCode);
                                    assertFalse(page1.body.contains(adminKey), "Audit response must never contain raw admin API key");
                                    assertFalse(page1.body.contains(viewerKey), "Audit response must never contain raw viewer API key");
                                    assertFalse(page1.body.contains("super-secret-password-should-not-leak"),
                                            "Audit response must never contain request body secrets");

                                    JsonObject json = new JsonObject(page1.body);
                                    JsonArray entries = json.getJsonArray("entries");
                                    assertEquals(2, entries.size());
                                    assertTrue(json.getBoolean("hasMore"));
                                    assertEquals("2", json.getString("nextCursor"));
                                    // Newest first: DELETE then PUT
                                    assertEquals("DELETE", entries.getJsonObject(0).getString("method"));
                                    assertEquals("sec-admin", entries.getJsonObject(0).getString("actor"));
                                    assertEquals("ADMIN", entries.getJsonObject(0).getString("role"));
                                    assertEquals("SUCCESS", entries.getJsonObject(0).getString("outcome"));
                                    assertEquals(200, entries.getJsonObject(0).getInteger("statusCode"));
                                    assertEquals("PUT", entries.getJsonObject(1).getString("method"));
                                });
                                return sendToPort(client, port, HttpMethod.GET, "/api/admin/audit?cursor=2&limit=2", viewerKey, null);
                            })
                            .compose(page2 -> {
                                testContext.verify(() -> {
                                    assertEquals(200, page2.statusCode);
                                    JsonObject json = new JsonObject(page2.body);
                                    JsonArray entries = json.getJsonArray("entries");
                                    // Bounded to max-entries=3, so page 2 has only 1 entry (the ADMIN POST)
                                    assertEquals(1, entries.size());
                                    assertFalse(json.getBoolean("hasMore"));
                                    assertEquals("0", json.getString("nextCursor"));
                                    assertEquals("POST", entries.getJsonObject(0).getString("method"));
                                    assertEquals("sec-admin", entries.getJsonObject(0).getString("actor"));
                                });
                                return vertx.undeploy(id);
                            });
                })
                .onComplete(testContext.succeedingThenComplete());
    }

    private Future<ResponseData> sendToPort(HttpClient client, int port, HttpMethod method, String path,
            String apiKey, JsonObject body) {
        return client.request(method, port, "127.0.0.1", path)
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
                    assertEquals("DISABLED", json.getJsonObject("components").getJsonObject("redis").getString("status"));
                    assertEquals("DISABLED", json.getJsonObject("components").getJsonObject("kafka").getString("status"));
                    testContext.completeNow();
                })));
    }

    @Test
    void bindsConfiguredDynamqAdminPortIgnoringFlatAdminPortKey(Vertx vertx, VertxTestContext testContext) throws Exception {
        int customPort = findFreePort();
        int ignoredFlatPort = findFreePort();
        JsonObject config = new JsonObject()
                .put("admin.port", ignoredFlatPort)
                .put("dynamq", new JsonObject()
                        .put("redis", new JsonObject().put("enabled", false))
                        .put("kafka", new JsonObject().put("enabled", false))
                        .put("admin", new JsonObject()
                                .put("port", customPort)
                                .put("auth", new JsonObject()
                                        .put("enabled", true)
                                        .put("api-key", API_KEY))));

        AdminApiVerticle verticle = new AdminApiVerticle();
        vertx.deployVerticle(verticle, new DeploymentOptions().setConfig(config))
                .compose(id -> {
                    testContext.verify(() -> assertEquals(customPort, verticle.getActualPort()));
                    HttpClient client = vertx.createHttpClient();
                    return client.request(HttpMethod.GET, customPort, "127.0.0.1", "/health")
                            .compose(req -> req.send())
                            .compose(resp -> resp.body().map(b -> new ResponseData(resp.statusCode(), b.toString())))
                            .compose(resp -> {
                                testContext.verify(() -> {
                                    assertEquals(200, resp.statusCode);
                                    assertEquals("UP", new JsonObject(resp.body).getString("status"));
                                });
                                return vertx.undeploy(id);
                            });
                })
                .onComplete(testContext.succeedingThenComplete());
    }

    @Test
    void failureHandlerProducesValidJsonForSpecialCharactersAndNullMessages(Vertx vertx, VertxTestContext testContext) {
        AdminApiVerticle verticle = new AdminApiVerticle();
        JsonObject config = buildConfig(new JsonArray(), 1024L);

        vertx.deployVerticle(verticle, new DeploymentOptions().setConfig(config))
                .compose(id -> {
                    io.vertx.ext.web.Router router = verticle.createRouter();
                    router.get("/api/test/boom").handler(ctx -> ctx.fail(500, new RuntimeException("Bad \"quote\"\nline\\slash")));
                    router.get("/api/test/nullmsg").handler(ctx -> ctx.fail(500, new RuntimeException((String) null)));

                    return vertx.createHttpServer().requestHandler(router).listen(0, "127.0.0.1")
                            .compose(server -> {
                                int port = server.actualPort();
                                HttpClient client = vertx.createHttpClient();
                                return client.request(HttpMethod.GET, port, "127.0.0.1", "/api/test/boom")
                                        .compose(req -> req.send().compose(resp -> resp.body()
                                                .map(b -> new ResponseData(resp.statusCode(), b.toString()))))
                                        .compose(resp -> {
                                            testContext.verify(() -> {
                                                assertEquals(500, resp.statusCode);
                                                JsonObject json = new JsonObject(resp.body);
                                                assertTrue(json.getBoolean("error"));
                                                assertEquals("Bad \"quote\"\nline\\slash", json.getString("message"));
                                            });
                                            return client.request(HttpMethod.GET, port, "127.0.0.1", "/api/test/nullmsg")
                                                    .compose(req -> req.send().compose(r -> r.body()
                                                            .map(b -> new ResponseData(r.statusCode(), b.toString()))));
                                        })
                                        .compose(resp -> {
                                            testContext.verify(() -> {
                                                assertEquals(500, resp.statusCode);
                                                JsonObject json = new JsonObject(resp.body);
                                                assertTrue(json.getBoolean("error"));
                                                assertEquals("Unknown error", json.getString("message"));
                                            });
                                            return server.close();
                                        });
                            })
                            .compose(v -> vertx.undeploy(id));
                })
                .onComplete(testContext.succeedingThenComplete());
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
