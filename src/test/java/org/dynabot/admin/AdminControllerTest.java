package org.dynabot.admin;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.handler.BodyHandler;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.dynabot.acl.RedisAclProvider;
import org.dynabot.auth.RedisAuthProvider;
import org.dynabot.config.AppConfig;
import org.dynabot.retain.LocalRetainMessageStore;
import org.dynabot.retain.RedisRetainMessageStore;
import org.dynabot.routing.DataRoute;
import org.dynabot.routing.RouteManager;
import org.dynabot.session.RedisSessionManager;
import org.dynabot.testutil.FakeRedisSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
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

    @Test
    void cursorPaginationUsesBatchedMgetAndIncludesMetadata(Vertx vertx, VertxTestContext testContext) throws Throwable {
        FakeRedisSupport.InMemoryRedis redis = new FakeRedisSupport.InMemoryRedis();
        redis.scanPageSize = 2;

        for (int i = 1; i <= 5; i++) {
            String cid = "client-" + i;
            JsonObject sessionJson = new JsonObject()
                    .put("clientId", cid)
                    .put("username", "user-" + i)
                    .put("nodeId", "node-1")
                    .put("connectedAt", 1700000000000L);
            redis.api().set(List.of("dynamq:session:" + cid, sessionJson.encode()));
            if (i <= 3) {
                redis.api().set(List.of("dynamq:connection:" + cid, "node-1:conn-" + i));
            }
            redis.api().set(List.of("dynamq:subscriptions:" + cid, new JsonObject().put("t/" + i, 1).encode()));
        }

        AppConfig config = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("redis", new JsonObject().put("enabled", true))
                        .put("cluster", new JsonObject().put("node-name", "node-1")))));
        AdminController controller = new AdminController(vertx, config, redis.api(), null);

        Router router = Router.router(vertx);
        router.get("/api/admin/clients").handler(controller::getClients);
        router.get("/api/admin/subscriptions").handler(controller::getSubscriptions);

        HttpServer server = vertx.createHttpServer().requestHandler(router);
        HttpClient httpClient = vertx.createHttpClient();

        server.listen(0, "127.0.0.1")
                .compose(s -> {
                    int port = s.actualPort();
                    redis.commandsExecuted.clear();
                    redis.mgetCallCount.set(0);

                    // Page 1: limit=2
                    return requestJson(httpClient, port, "/api/admin/clients?cursor=0&limit=2")
                            .compose(page1 -> {
                                testContext.verify(() -> {
                                    assertEquals(2, page1.getJsonArray("clients").size());
                                    assertEquals(2, page1.getInteger("limit"));
                                    assertTrue(page1.getBoolean("hasMore"));
                                    assertEquals(page1.getString("cursor"), page1.getString("nextCursor"));
                                    assertNotEquals("0", page1.getString("nextCursor"));
                                    // Batched MGET: exactly 3 mget calls (sessions, subs, conns), no per-client get/exists
                                    assertEquals(3, redis.mgetCallCount.get(), "Expected 3 batched MGET calls");
                                    assertFalse(redis.commandsExecuted.contains("get"), "Must not fan out with per-client GET");
                                    assertFalse(redis.commandsExecuted.contains("exists"), "Must not fan out with per-client EXISTS");
                                    assertFalse(redis.commandsExecuted.contains("keys"), "Must never call KEYS");
                                });
                                String next = page1.getString("nextCursor");
                                return requestJson(httpClient, port, "/api/admin/clients?cursor=" + next + "&limit=99999");
                            })
                            .compose(page2 -> {
                                testContext.verify(() -> {
                                    // Strict max page size cap (500)
                                    assertEquals(500, page2.getInteger("limit"));
                                    assertEquals(3, page2.getJsonArray("clients").size());
                                    assertFalse(page2.getBoolean("hasMore"));
                                    assertEquals("0", page2.getString("nextCursor"));
                                });
                                redis.commandsExecuted.clear();
                                redis.mgetCallCount.set(0);
                                return requestJson(httpClient, port, "/api/admin/subscriptions?cursor=0&limit=2");
                            })
                            .compose(subsPage1 -> {
                                testContext.verify(() -> {
                                    assertEquals(2, subsPage1.getJsonArray("subscriptions").size());
                                    assertEquals(2, subsPage1.getInteger("limit"));
                                    assertTrue(subsPage1.getBoolean("hasMore"));
                                    assertNotEquals("0", subsPage1.getString("nextCursor"));
                                    assertEquals(1, redis.mgetCallCount.get(), "Subscriptions page must use single batched MGET");
                                    assertFalse(redis.commandsExecuted.contains("get"), "Must not fan out with per-client GET");
                                });
                                return s.close();
                            });
                })
                .onComplete(testContext.succeedingThenComplete());

        assertTrue(testContext.awaitCompletion(5, TimeUnit.SECONDS));
    }

    @Test
    void kickClientDeletesConnectionKeyAndPublishesSingleClusterKick(Vertx vertx, VertxTestContext testContext) throws Throwable {
        FakeRedisSupport.InMemoryRedis redis = new FakeRedisSupport.InMemoryRedis();
        String cid = "misbehaving-client";
        redis.api().sadd(List.of("dynamq:nodes:active", "node-1", "node-2", "node-3"));
        redis.api().set(List.of("dynamq:session:" + cid, "{\"clientId\":\"" + cid + "\"}"));
        redis.api().set(List.of("dynamq:connection:" + cid, "node-2:conn-99"));
        redis.api().set(List.of("dynamq:subscriptions:" + cid, "{\"a/b\":1}"));
        redis.api().sadd(List.of(RedisSessionManager.ACTIVE_SESSIONS_KEY, cid));
        redis.api().sadd(List.of(RedisSessionManager.ACTIVE_CONNECTIONS_KEY, cid));

        AppConfig config = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(new JsonObject()
                .put("dynamq", new JsonObject().put("redis", new JsonObject().put("enabled", true)))));
        AdminController controller = new AdminController(vertx, config, redis.api(), null);

        Router router = Router.router(vertx);
        router.delete("/api/admin/clients/:clientId").handler(controller::kickClient);

        HttpServer server = vertx.createHttpServer().requestHandler(router);
        HttpClient httpClient = vertx.createHttpClient();

        server.listen(0, "127.0.0.1")
                .compose(s -> sendHttp(httpClient, HttpMethod.DELETE, s.actualPort(), "/api/admin/clients/" + cid, null)
                        .compose(resp -> {
                            testContext.verify(() -> {
                                assertEquals(200, resp.statusCode);
                                assertTrue(new JsonObject(resp.body).getBoolean("success"));
                                assertFalse(redis.strings.containsKey("dynamq:session:" + cid));
                                assertFalse(redis.strings.containsKey("dynamq:connection:" + cid),
                                        "Connection key must be deleted on kick");
                                assertFalse(redis.strings.containsKey("dynamq:subscriptions:" + cid));
                                assertFalse(redis.sets.get(RedisSessionManager.ACTIVE_SESSIONS_KEY).contains(cid));
                                assertFalse(redis.sets.get(RedisSessionManager.ACTIVE_CONNECTIONS_KEY).contains(cid));

                                List<String> kickPublishes = redis.publishedMessages.stream()
                                        .filter(m -> m.startsWith("dynamq:cluster:kick::"))
                                        .toList();
                                assertEquals(1, kickPublishes.size(),
                                        "Must publish exactly one kick message even with 3 active nodes");
                                JsonObject kickPayload = new JsonObject(kickPublishes.get(0)
                                        .substring("dynamq:cluster:kick::".length()));
                                assertEquals(cid, kickPayload.getString("clientId"));
                                assertEquals("*", kickPayload.getString("targetNode"));
                            });
                            return s.close();
                        }))
                .onComplete(testContext.succeedingThenComplete());

        assertTrue(testContext.awaitCompletion(5, TimeUnit.SECONDS));
    }

    @Test
    void kickClientRemovesOfflineSubscriptionIndexAndPublishesOfflineRemove(Vertx vertx, VertxTestContext testContext) throws Throwable {
        FakeRedisSupport.InMemoryRedis redis = new FakeRedisSupport.InMemoryRedis();
        String cid = "offline-kicked-client";
        redis.api().set(List.of("dynamq:session:" + cid, "{\"clientId\":\"" + cid + "\"}"));
        redis.api().set(List.of("dynamq:subscriptions:" + cid, "{\"alerts/#\":1}"));
        redis.api().sadd(List.of(org.dynabot.subscription.SubscriptionManager.OFFLINE_CLIENTS_KEY, cid));

        AppConfig config = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(new JsonObject()
                .put("dynamq", new JsonObject().put("redis", new JsonObject().put("enabled", true)))));
        AdminController controller = new AdminController(vertx, config, redis.api(), null);

        Router router = Router.router(vertx);
        router.delete("/api/admin/clients/:clientId").handler(controller::kickClient);

        HttpServer server = vertx.createHttpServer().requestHandler(router);
        HttpClient httpClient = vertx.createHttpClient();

        server.listen(0, "127.0.0.1")
                .compose(s -> sendHttp(httpClient, HttpMethod.DELETE, s.actualPort(), "/api/admin/clients/" + cid, null)
                        .compose(resp -> {
                            testContext.verify(() -> {
                                assertEquals(200, resp.statusCode);
                                assertFalse(redis.sets.get(org.dynabot.subscription.SubscriptionManager.OFFLINE_CLIENTS_KEY).contains(cid),
                                        "Admin kick must remove client from Redis offline index");
                                String prefix = org.dynabot.subscription.SubscriptionManager.OFFLINE_SYNC_CHANNEL + "::";
                                List<String> offlineRemoves = redis.publishedMessages.stream()
                                        .filter(m -> m.startsWith(prefix))
                                        .toList();
                                assertEquals(1, offlineRemoves.size(),
                                        "Admin kick must publish offline remove event");
                                JsonObject payload = new JsonObject(offlineRemoves.get(0).substring(prefix.length()));
                                assertEquals("remove", payload.getString("action"));
                                assertEquals(cid, payload.getString("clientId"));
                                assertEquals("admin-api", payload.getString("sourceNode"));
                            });
                            return s.close();
                        }))
                .onComplete(testContext.succeedingThenComplete());

        assertTrue(testContext.awaitCompletion(5, TimeUnit.SECONDS));
    }

    @Test
    void atomicAclRulesPreserveConcurrentUpdatesAndPublishSyncEvents(Vertx vertx, VertxTestContext testContext) throws Throwable {
        FakeRedisSupport.InMemoryRedis redis = new FakeRedisSupport.InMemoryRedis();
        AppConfig config = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(new JsonObject()
                .put("dynamq", new JsonObject().put("redis", new JsonObject().put("enabled", true)))));
        AdminController controller = new AdminController(vertx, config, redis.api(), null);

        Router router = Router.router(vertx);
        router.route().handler(BodyHandler.create());
        router.get("/api/admin/acl/rules").handler(controller::getAclRules);
        router.post("/api/admin/acl/rules").handler(controller::addAclRule);
        router.delete("/api/admin/acl/rules/:ruleId").handler(controller::deleteAclRule);

        HttpServer server = vertx.createHttpServer().requestHandler(router);
        HttpClient httpClient = vertx.createHttpClient();

        server.listen(0, "127.0.0.1")
                .compose(s -> {
                    int port = s.actualPort();
                    // Fire 5 concurrent POSTs
                    List<Future<HttpResp>> creates = new ArrayList<>();
                    for (int i = 1; i <= 5; i++) {
                        JsonObject payload = new JsonObject()
                                .put("topicPattern", "sensors/" + i + "/#")
                                .put("action", "publish")
                                .put("allow", true)
                                .put("priority", i * 10);
                        creates.add(sendHttp(httpClient, HttpMethod.POST, port, "/api/admin/acl/rules", payload.encode()));
                    }

                    return Future.all(creates)
                            .compose(cf -> {
                                Set<String> createdIds = new HashSet<>();
                                testContext.verify(() -> {
                                    for (Future<HttpResp> f : creates) {
                                        assertEquals(200, f.result().statusCode);
                                        JsonObject body = new JsonObject(f.result().body);
                                        assertTrue(body.getBoolean("success"));
                                        createdIds.add(body.getJsonObject("rule").getString("id"));
                                    }
                                    assertEquals(5, createdIds.size());
                                    assertEquals(5, redis.hashes.get(RedisAclProvider.ACL_RULES_HASH_KEY).size());
                                    long syncEvents = redis.publishedMessages.stream()
                                            .filter(m -> m.startsWith(RedisAclProvider.ACL_SYNC_CHANNEL + "::"))
                                            .count();
                                    assertEquals(5, syncEvents, "Each addRule must publish a dynamq:acl:sync event");
                                });

                                String firstId = createdIds.iterator().next();
                                return sendHttp(httpClient, HttpMethod.DELETE, port, "/api/admin/acl/rules/" + firstId, null)
                                        .compose(delResp -> {
                                            testContext.verify(() -> {
                                                assertEquals(200, delResp.statusCode);
                                                assertEquals(4, redis.hashes.get(RedisAclProvider.ACL_RULES_HASH_KEY).size());
                                                long syncEvents = redis.publishedMessages.stream()
                                                        .filter(m -> m.startsWith(RedisAclProvider.ACL_SYNC_CHANNEL + "::"))
                                                        .count();
                                                assertEquals(6, syncEvents, "deleteRule must also publish a dynamq:acl:sync event");
                                            });
                                            return sendHttp(httpClient, HttpMethod.DELETE, port, "/api/admin/acl/rules/nonexistent", null);
                                        })
                                        .compose(missingDel -> {
                                            testContext.verify(() -> assertEquals(404, missingDel.statusCode));
                                            return requestJson(httpClient, port, "/api/admin/acl/rules");
                                        })
                                        .compose(listResp -> {
                                            testContext.verify(() -> {
                                                JsonArray rules = listResp.getJsonArray("rules");
                                                assertEquals(4, rules.size());
                                                // Verify sorted descending by priority
                                                int prevPriority = Integer.MAX_VALUE;
                                                for (int i = 0; i < rules.size(); i++) {
                                                    int p = rules.getJsonObject(i).getInteger("priority");
                                                    assertTrue(p <= prevPriority);
                                                    prevPriority = p;
                                                }
                                            });
                                            return s.close();
                                        });
                            });
                })
                .onComplete(testContext.succeedingThenComplete());

        assertTrue(testContext.awaitCompletion(5, TimeUnit.SECONDS));
    }

    @Test
    void routeValidationRejectsInvalidInputWithHttp400(Vertx vertx, VertxTestContext testContext) throws Throwable {
        AppConfig config = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(new JsonObject()
                .put("dynamq", new JsonObject().put("redis", new JsonObject().put("enabled", false)))));
        RouteManager routeManager = new RouteManager(vertx, config);
        AdminController controller = new AdminController(vertx, config, null, routeManager);

        Router router = Router.router(vertx);
        router.route().handler(BodyHandler.create());
        router.post("/api/admin/routes").handler(controller::addRoute);
        router.put("/api/admin/routes/:routeId").handler(controller::updateRoute);

        HttpServer server = vertx.createHttpServer().requestHandler(router);
        HttpClient httpClient = vertx.createHttpClient();

        server.listen(0, "127.0.0.1")
                .compose(s -> {
                    int port = s.actualPort();
                    // 1. Malformed JSON
                    return sendHttp(httpClient, HttpMethod.POST, port, "/api/admin/routes", "{not-json")
                            .compose(r -> {
                                testContext.verify(() -> {
                                    assertEquals(400, r.statusCode);
                                    assertTrue(new JsonObject(r.body).getBoolean("error"));
                                });
                                // 2. Empty body
                                return sendHttp(httpClient, HttpMethod.POST, port, "/api/admin/routes", null);
                            })
                            .compose(r -> {
                                testContext.verify(() -> assertEquals(400, r.statusCode));
                                // 3. Missing kafkaTopic
                                return sendHttp(httpClient, HttpMethod.POST, port, "/api/admin/routes",
                                        new JsonObject().put("mqttTopicPattern", "sensors/#").encode());
                            })
                            .compose(r -> {
                                testContext.verify(() -> assertEquals(400, r.statusCode));
                                // 4. Invalid transformType
                                return sendHttp(httpClient, HttpMethod.POST, port, "/api/admin/routes",
                                        new JsonObject()
                                                .put("mqttTopicPattern", "sensors/#")
                                                .put("kafkaTopic", "iot-events")
                                                .put("transformType", "INVALID_ENUM").encode());
                            })
                            .compose(r -> {
                                testContext.verify(() -> {
                                    assertEquals(400, r.statusCode);
                                    assertTrue(new JsonObject(r.body).getString("message").contains("Invalid transformType"));
                                });
                                // 5. Create valid route then send invalid update
                                return sendHttp(httpClient, HttpMethod.POST, port, "/api/admin/routes",
                                        new JsonObject()
                                                .put("mqttTopicPattern", "sensors/#")
                                                .put("kafkaTopic", "iot-events")
                                                .put("transformType", "RAW").encode());
                            })
                            .compose(created -> {
                                String routeId = new JsonObject(created.body).getJsonObject("route").getString("id");
                                return sendHttp(httpClient, HttpMethod.PUT, port, "/api/admin/routes/" + routeId,
                                        new JsonObject()
                                                .put("mqttTopicPattern", "new/topic/#")
                                                .put("transformType", "NO_SUCH_TYPE").encode())
                                        .compose(badUpdate -> {
                                            testContext.verify(() -> {
                                                assertEquals(400, badUpdate.statusCode);
                                                // Existing route must not be partially mutated
                                                DataRoute stored = routeManager.getRoute(routeId);
                                                assertEquals("sensors/#", stored.getMqttTopicPattern());
                                                assertEquals(DataRoute.TransformType.RAW, stored.getTransformType());
                                            });
                                            routeManager.stop();
                                            return s.close();
                                        });
                            });
                })
                .onComplete(testContext.succeedingThenComplete());

        assertTrue(testContext.awaitCompletion(5, TimeUnit.SECONDS));
    }

    @Test
    void dashboardReturnsRealUptimeAndAccurateOnlineClientCount(Vertx vertx, VertxTestContext testContext) throws Throwable {
        FakeRedisSupport.InMemoryRedis redis = new FakeRedisSupport.InMemoryRedis();
        // 5 persisted sessions, but only 2 currently online connections
        redis.api().sadd(List.of(RedisSessionManager.ACTIVE_SESSIONS_KEY, "c1", "c2", "c3", "c4", "c5"));
        redis.api().sadd(List.of(RedisSessionManager.ACTIVE_CONNECTIONS_KEY, "c1", "c2"));
        redis.api().sadd(List.of("dynamq:nodes:active", "node-1"));

        AppConfig config = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(new JsonObject()
                .put("dynamq", new JsonObject().put("redis", new JsonObject().put("enabled", true)))));
        AdminController controller = new AdminController(vertx, config, redis.api(), null);

        Router router = Router.router(vertx);
        router.get("/api/admin/dashboard").handler(controller::getDashboard);

        HttpServer server = vertx.createHttpServer().requestHandler(router);
        HttpClient httpClient = vertx.createHttpClient();

        server.listen(0, "127.0.0.1")
                .compose(s -> requestJson(httpClient, s.actualPort(), "/api/admin/dashboard")
                        .compose(dashboard -> {
                            testContext.verify(() -> {
                                assertEquals(2, dashboard.getInteger("connectedClients"),
                                        "Dashboard must count active online connections, not offline sessions");
                                assertEquals(1, dashboard.getInteger("activeNodes"));
                                String uptime = dashboard.getString("uptime");
                                assertNotNull(uptime);
                                assertFalse(uptime.isBlank());
                                assertNotEquals("N/A", uptime, "Dashboard uptime must not be hardcoded N/A");
                                assertTrue(uptime.endsWith("s"), "Expected formatted uptime string, got: " + uptime);
                            });
                            return s.close();
                        }))
                .onComplete(testContext.succeedingThenComplete());

        assertTrue(testContext.awaitCompletion(5, TimeUnit.SECONDS));
    }

    @Test
    void retainedMessagesApiSupportsScanPaginationPrefixFilterSlashDeletionAndClusterSync(
            Vertx vertx, VertxTestContext testContext) throws Throwable {
        FakeRedisSupport.InMemoryRedis redis = new FakeRedisSupport.InMemoryRedis();
        redis.scanPageSize = 2;

        AppConfig config = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("redis", new JsonObject().put("enabled", true))
                        .put("cluster", new JsonObject().put("node-name", "node-1")))));
        RedisRetainMessageStore retainStore = new RedisRetainMessageStore(vertx, config, redis.api());
        AdminController controller = new AdminController(vertx, config, redis.api(), null, retainStore, null);

        Router router = Router.router(vertx);
        router.get("/api/admin/retained").handler(controller::getRetainedMessages);
        router.delete("/api/admin/retained").handler(controller::deleteRetainedMessage);
        router.delete("/api/admin/retained/*").handler(controller::deleteRetainedMessage);

        HttpServer server = vertx.createHttpServer().requestHandler(router);
        HttpClient httpClient = vertx.createHttpClient();

        Future.all(
                retainStore.store("sensors/room1/temp", Buffer.buffer("21.5"), 1),
                retainStore.store("sensors/room2/humidity", Buffer.buffer("55%"), 0),
                retainStore.store("sensors/room+3/temp", Buffer.buffer("23.0"), 1),
                retainStore.store("alerts/fire/zone1", Buffer.buffer("OK"), 2))
                .compose(v -> {
                    redis.publishedMessages.clear();
                    redis.commandsExecuted.clear();
                    return server.listen(0, "127.0.0.1");
                })
                .compose(s -> {
                    int port = s.actualPort();
                    // 1. Cursor pagination with prefix=sensors/
                    return requestJson(httpClient, port, "/api/admin/retained?prefix=sensors/&cursor=0&limit=2")
                            .compose(page1 -> {
                                testContext.verify(() -> {
                                    JsonArray msgs = page1.getJsonArray("messages");
                                    assertEquals(2, msgs.size());
                                    assertTrue(page1.getBoolean("hasMore"));
                                    assertNotEquals("0", page1.getString("nextCursor"));
                                    for (int i = 0; i < msgs.size(); i++) {
                                        assertTrue(msgs.getJsonObject(i).getString("topic").startsWith("sensors/"));
                                    }
                                    assertFalse(redis.commandsExecuted.contains("keys"), "Must never call KEYS");
                                });
                                String next = page1.getString("nextCursor");
                                return requestJson(httpClient, port, "/api/admin/retained?prefix=sensors/&cursor=" + next + "&limit=2");
                            })
                            .compose(page2 -> {
                                testContext.verify(() -> {
                                    assertEquals(1, page2.getJsonArray("messages").size());
                                    assertFalse(page2.getBoolean("hasMore"));
                                    assertEquals("0", page2.getString("nextCursor"));
                                });
                                // 2. Delete slash-containing topic via wildcard path
                                return sendHttp(httpClient, HttpMethod.DELETE, port,
                                        "/api/admin/retained/sensors/room+3/temp", null);
                            })
                            .compose(del1 -> {
                                testContext.verify(() -> {
                                    assertEquals(200, del1.statusCode);
                                    assertEquals("sensors/room+3/temp", new JsonObject(del1.body).getString("topic"));
                                    assertFalse(redis.strings.containsKey("dynamq:retain:sensors/room+3/temp"));
                                    List<String> syncs = redis.publishedMessages.stream()
                                            .filter(m -> m.startsWith("dynamq:retain:sync::"))
                                            .toList();
                                    assertEquals(1, syncs.size());
                                    JsonObject syncJson = new JsonObject(syncs.get(0).substring("dynamq:retain:sync::".length()));
                                    assertEquals("remove", syncJson.getString("action"));
                                    assertEquals("sensors/room+3/temp", syncJson.getString("topic"));
                                });
                                // 3. Delete slash-containing topic via query param
                                return sendHttp(httpClient, HttpMethod.DELETE, port,
                                        "/api/admin/retained?topic=alerts/fire/zone1", null);
                            })
                            .compose(del2 -> {
                                testContext.verify(() -> {
                                    assertEquals(200, del2.statusCode);
                                    assertFalse(redis.strings.containsKey("dynamq:retain:alerts/fire/zone1"));
                                    long syncCount = redis.publishedMessages.stream()
                                            .filter(m -> m.startsWith("dynamq:retain:sync::"))
                                            .count();
                                    assertEquals(2, syncCount);
                                });
                                return s.close();
                            });
                })
                .onComplete(testContext.succeedingThenComplete());

        assertTrue(testContext.awaitCompletion(5, TimeUnit.SECONDS));
    }

    @Test
    void retainedMessagesApiWorksWithLocalInMemoryStoreWhenRedisDisabled(
            Vertx vertx, VertxTestContext testContext) throws Throwable {
        AppConfig config = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(new JsonObject()
                .put("dynamq", new JsonObject().put("redis", new JsonObject().put("enabled", false)))));
        LocalRetainMessageStore localStore = new LocalRetainMessageStore(config);
        AdminController controller = new AdminController(vertx, config, null, null, localStore, null);

        Router router = Router.router(vertx);
        router.get("/api/admin/retained").handler(controller::getRetainedMessages);
        router.delete("/api/admin/retained/*").handler(controller::deleteRetainedMessage);

        HttpServer server = vertx.createHttpServer().requestHandler(router);
        HttpClient httpClient = vertx.createHttpClient();

        Future.all(
                localStore.store("factory/a/temp", Buffer.buffer("10"), 1),
                localStore.store("factory/b/temp", Buffer.buffer("20"), 1),
                localStore.store("office/c/temp", Buffer.buffer("30"), 0))
                .compose(v -> server.listen(0, "127.0.0.1"))
                .compose(s -> {
                    int port = s.actualPort();
                    return requestJson(httpClient, port, "/api/admin/retained?prefix=factory/&cursor=0&limit=1")
                            .compose(page1 -> {
                                testContext.verify(() -> {
                                    assertEquals(1, page1.getJsonArray("messages").size());
                                    assertEquals("factory/a/temp", page1.getJsonArray("messages").getJsonObject(0).getString("topic"));
                                    assertTrue(page1.getBoolean("hasMore"));
                                    assertEquals("1", page1.getString("nextCursor"));
                                });
                                return sendHttp(httpClient, HttpMethod.DELETE, port, "/api/admin/retained/factory/a/temp", null);
                            })
                            .compose(del -> {
                                testContext.verify(() -> {
                                    assertEquals(200, del.statusCode);
                                    assertEquals(2, localStore.getRetainCount());
                                });
                                return s.close();
                            });
                })
                .onComplete(testContext.succeedingThenComplete());

        assertTrue(testContext.awaitCompletion(5, TimeUnit.SECONDS));
    }

    @Test
    void mqttUsersApiSupportsScanPaginationAsyncBcryptHashingAuthVerificationAndDeletion(
            Vertx vertx, VertxTestContext testContext) throws Throwable {
        FakeRedisSupport.InMemoryRedis redis = new FakeRedisSupport.InMemoryRedis();
        redis.scanPageSize = 2;

        AppConfig config = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("redis", new JsonObject().put("enabled", true))
                        .put("auth", new JsonObject().put("bcrypt-cost", 4)))));
        AdminController controller = new AdminController(vertx, config, redis.api(), null);
        RedisAuthProvider authProvider = new RedisAuthProvider(vertx, redis.api(), config);

        Router router = Router.router(vertx);
        router.route().handler(BodyHandler.create());
        router.get("/api/admin/users").handler(controller::getUsers);
        router.post("/api/admin/users").handler(controller::createUser);
        router.delete("/api/admin/users/:username").handler(controller::deleteUser);

        HttpServer server = vertx.createHttpServer().requestHandler(router);
        HttpClient httpClient = vertx.createHttpClient();

        server.listen(0, "127.0.0.1")
                .compose(s -> {
                    int port = s.actualPort();
                    // 1. Validation error on missing password
                    return sendHttp(httpClient, HttpMethod.POST, port, "/api/admin/users",
                            new JsonObject().put("username", "alice").encode())
                            .compose(bad -> {
                                testContext.verify(() -> assertEquals(400, bad.statusCode));
                                // 2. Create 3 users
                                return Future.all(
                                        sendHttp(httpClient, HttpMethod.POST, port, "/api/admin/users",
                                                new JsonObject().put("username", "alice").put("password", "AliceSecret!1").encode()),
                                        sendHttp(httpClient, HttpMethod.POST, port, "/api/admin/users",
                                                new JsonObject().put("username", "bob").put("password", "BobSecret!20").encode()),
                                        sendHttp(httpClient, HttpMethod.POST, port, "/api/admin/users",
                                                new JsonObject().put("username", "charlie").put("password", "CharlieSecret!3").encode()));
                            })
                            .compose(cf -> {
                                HttpResp aliceResp = cf.resultAt(0);
                                testContext.verify(() -> {
                                    assertEquals(201, aliceResp.statusCode);
                                    assertFalse(aliceResp.body.contains("AliceSecret!1"), "Response must never contain plaintext password");
                                    assertFalse(aliceResp.body.contains("$2a$"), "Response must never contain BCrypt hash");
                                    assertFalse(aliceResp.body.contains("password"), "Response must not expose password field");
                                    String storedHash = redis.strings.get(RedisAuthProvider.USER_KEY_PREFIX + "alice");
                                    assertNotNull(storedHash);
                                    assertTrue(storedHash.startsWith("$2a$"), "Stored credential must be a BCrypt hash");
                                });
                                // 3. Verify authentication succeeds with RedisAuthProvider
                                return authProvider.authenticate("client-1", "alice", "AliceSecret!1");
                            })
                            .compose(authResult -> {
                                testContext.verify(() -> assertTrue(authResult.isSuccess()));
                                redis.commandsExecuted.clear();
                                // 4. Cursor pagination on GET /api/admin/users
                                return requestJson(httpClient, port, "/api/admin/users?cursor=0&limit=2");
                            })
                            .compose(page1 -> {
                                testContext.verify(() -> {
                                    assertEquals(2, page1.getJsonArray("users").size());
                                    assertTrue(page1.getBoolean("hasMore"));
                                    assertNotEquals("0", page1.getString("nextCursor"));
                                    assertFalse(page1.encode().contains("$2a$"), "List must never expose BCrypt hashes");
                                    assertFalse(page1.encode().contains("Secret"), "List must never expose passwords");
                                    assertFalse(redis.commandsExecuted.contains("keys"), "Must never call Redis KEYS");
                                });
                                String next = page1.getString("nextCursor");
                                return requestJson(httpClient, port, "/api/admin/users?cursor=" + next + "&limit=2");
                            })
                            .compose(page2 -> {
                                testContext.verify(() -> {
                                    assertEquals(1, page2.getJsonArray("users").size());
                                    assertFalse(page2.getBoolean("hasMore"));
                                    assertEquals("0", page2.getString("nextCursor"));
                                });
                                // 5. Delete user
                                return sendHttp(httpClient, HttpMethod.DELETE, port, "/api/admin/users/alice", null);
                            })
                            .compose(del -> {
                                testContext.verify(() -> {
                                    assertEquals(200, del.statusCode);
                                    assertFalse(redis.strings.containsKey(RedisAuthProvider.USER_KEY_PREFIX + "alice"));
                                });
                                // 6. Delete non-existent user -> 404
                                return sendHttp(httpClient, HttpMethod.DELETE, port, "/api/admin/users/alice", null);
                            })
                            .compose(notFound -> {
                                testContext.verify(() -> assertEquals(404, notFound.statusCode));
                                return s.close();
                            });
                })
                .onComplete(testContext.succeedingThenComplete());

        assertTrue(testContext.awaitCompletion(10, TimeUnit.SECONDS));
    }

    @Test
    void auditStorePersistsBoundedEntriesInRedisAndPaginatesNewestFirst(
            Vertx vertx, VertxTestContext testContext) throws Throwable {
        FakeRedisSupport.InMemoryRedis redis = new FakeRedisSupport.InMemoryRedis();
        AppConfig config = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("redis", new JsonObject().put("enabled", true))
                        .put("admin", new JsonObject()
                                .put("audit", new JsonObject().put("max-entries", 3))))));

        AdminAuditStore auditStore = new AdminAuditStore(config, redis.api());
        AdminController controller = new AdminController(vertx, config, redis.api(), null, null, auditStore);

        Router router = Router.router(vertx);
        router.get("/api/admin/audit").handler(controller::getAuditLogs);

        HttpServer server = vertx.createHttpServer().requestHandler(router);
        HttpClient httpClient = vertx.createHttpClient();

        // Record 4 entries sequentially (max-entries=3 should trim the oldest #1)
        auditStore.record(new JsonObject().put("id", "e1").put("method", "POST").put("resource", "users/1"))
                .compose(v -> auditStore.record(new JsonObject().put("id", "e2").put("method", "POST").put("resource", "users/2")))
                .compose(v -> auditStore.record(new JsonObject().put("id", "e3").put("method", "PUT").put("resource", "routes/3")))
                .compose(v -> auditStore.record(new JsonObject().put("id", "e4").put("method", "DELETE").put("resource", "retained/a/b")))
                .compose(v -> server.listen(0, "127.0.0.1"))
                .compose(s -> {
                    int port = s.actualPort();
                    return requestJson(httpClient, port, "/api/admin/audit?cursor=0&limit=2")
                            .compose(page1 -> {
                                testContext.verify(() -> {
                                    assertEquals(3, redis.lists.get(AdminAuditStore.AUDIT_KEY).size(),
                                            "Redis list must be trimmed to max-entries=3");
                                    JsonArray entries = page1.getJsonArray("entries");
                                    assertEquals(2, entries.size());
                                    assertEquals("e4", entries.getJsonObject(0).getString("id"));
                                    assertEquals("e3", entries.getJsonObject(1).getString("id"));
                                    assertTrue(page1.getBoolean("hasMore"));
                                    assertEquals("2", page1.getString("nextCursor"));
                                });
                                return requestJson(httpClient, port, "/api/admin/audit?cursor=2&limit=2");
                            })
                            .compose(page2 -> {
                                testContext.verify(() -> {
                                    JsonArray entries = page2.getJsonArray("entries");
                                    assertEquals(1, entries.size());
                                    assertEquals("e2", entries.getJsonObject(0).getString("id"));
                                    assertFalse(page2.getBoolean("hasMore"));
                                    assertEquals("0", page2.getString("nextCursor"));
                                });
                                return s.close();
                            });
                })
                .onComplete(testContext.succeedingThenComplete());

        assertTrue(testContext.awaitCompletion(5, TimeUnit.SECONDS));
    }

    private Future<HttpResp> sendHttp(HttpClient client, HttpMethod method, int port, String uri, String body) {
        return client.request(method, port, "127.0.0.1", uri)
                .compose(req -> {
                    if (body != null) {
                        req.putHeader("Content-Type", "application/json");
                        return req.send(Buffer.buffer(body));
                    }
                    return req.send();
                })
                .compose(resp -> resp.body().map(b -> new HttpResp(resp.statusCode(), b.toString())));
    }

    private record HttpResp(int statusCode, String body) {
    }

    private io.vertx.core.Future<JsonObject> requestJson(HttpClient client, int port, String uri) {
        return client.request(HttpMethod.GET, port, "127.0.0.1", uri)
                .compose(req -> req.send().compose(HttpClientResponse::body))
                .map(buf -> new JsonObject(buf.toString()));
    }
}
