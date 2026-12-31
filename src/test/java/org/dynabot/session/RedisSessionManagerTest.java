package org.dynabot.session;

import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.dynabot.config.AppConfig;
import org.dynabot.testutil.InMemoryRedisAPI;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(VertxExtension.class)
class RedisSessionManagerTest {

    @Test
    void redactsPasswordWithEmptyUsername() {
        String sanitized = RedisSessionManager.sanitizeRedisUri("redis://:supersecret@host.docker.internal:6379");
        assertEquals("redis://host.docker.internal:6379", sanitized);
        assertFalse(sanitized.contains("supersecret"));
    }

    @Test
    void redactsUsernamePasswordPathAndQuery() {
        String sanitized = RedisSessionManager.sanitizeRedisUri("redis://admin:p4ssw0rd@redis.internal:6379/2?timeout=5");
        assertEquals("redis://redis.internal:6379", sanitized);
        assertFalse(sanitized.contains("admin"));
        assertFalse(sanitized.contains("p4ssw0rd"));
    }

    @Test
    void preservesRedissTlsSchemeAndPort() {
        String sanitized = RedisSessionManager.sanitizeRedisUri("rediss://user:secret@redis.prod.local:6380");
        assertEquals("rediss://redis.prod.local:6380", sanitized);
        assertFalse(sanitized.contains("secret"));
    }

    @Test
    void preservesUriWithoutUserinfo() {
        assertEquals("redis://localhost:6379",
                RedisSessionManager.sanitizeRedisUri("redis://localhost:6379"));
    }

    @Test
    void handlesUriWithoutExplicitPort() {
        assertEquals("redis://redis.internal",
                RedisSessionManager.sanitizeRedisUri("redis://:secret@redis.internal"));
    }

    @Test
    void redactsPasswordContainingAtSign() {
        String sanitized = RedisSessionManager.sanitizeRedisUri("redis://:p@ssw@rd@redis.internal:6379/0");
        assertEquals("redis://redis.internal:6379", sanitized);
        assertFalse(sanitized.contains("p@ss"));
    }

    @Test
    void handlesIpv6Host() {
        assertEquals("redis://[::1]:6379",
                RedisSessionManager.sanitizeRedisUri("redis://:secret@[::1]:6379"));
    }

    @Test
    void handlesMalformedStringWithoutThrowingOrLeaking() {
        String sanitized = RedisSessionManager.sanitizeRedisUri("not a valid uri secret123");
        assertEquals("<redacted>", sanitized);
        assertFalse(sanitized.contains("secret123"));
    }

    @Test
    void handlesNullAndBlankStrings() {
        assertEquals("<unconfigured>", RedisSessionManager.sanitizeRedisUri(null));
        assertEquals("<unconfigured>", RedisSessionManager.sanitizeRedisUri("   "));
    }

    private AppConfig createConfig(String nodeName, int keepAliveMax, int sessionExpiry) {
        return new AppConfig(org.dynabot.TestConfigs.withTestSecurity(new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("cluster", new JsonObject().put("node-name", nodeName))
                        .put("mqtt", new JsonObject()
                                .put("keep-alive-max", keepAliveMax)
                                .put("session-expiry", sessionExpiry))
                        .put("redis", new JsonObject().put("enabled", true)))));
    }

    @Test
    void cleanSessionHasPositiveBoundedTtlAndPersistentUsesSessionExpiry(Vertx vertx, VertxTestContext ctx) {
        InMemoryRedisAPI redis = new InMemoryRedisAPI();
        AppConfig config = createConfig("node-1", 10, 7200);
        RedisSessionManager manager = new RedisSessionManager(vertx, config, redis.api());

        manager.createSession("clean-client", true)
                .compose(clean -> {
                    ctx.verify(() -> {
                        String sessionKey = RedisSessionManager.SESSION_KEY_PREFIX + "clean-client";
                        assertTrue(redis.hasTtl(sessionKey), "Clean session must have a positive TTL");
                        long ttl = redis.getTtlSeconds(sessionKey);
                        assertTrue(ttl >= 60 && ttl <= 600, "Clean session TTL should be bounded, got " + ttl);
                    });
                    return manager.createSession("persist-client", false);
                })
                .onComplete(ctx.succeeding(persistent -> {
                    ctx.verify(() -> {
                        String sessionKey = RedisSessionManager.SESSION_KEY_PREFIX + "persist-client";
                        assertTrue(redis.hasTtl(sessionKey));
                        assertEquals(7200, redis.getTtlSeconds(sessionKey));

                        String connKey = RedisSessionManager.CONNECTION_KEY_PREFIX + "persist-client";
                        String connVal = redis.getRaw(connKey);
                        assertEquals("node-1:" + persistent.getConnectionId(), connVal);
                    });
                    ctx.completeNow();
                }));
    }

    @Test
    void persistentDisconnectPersistsSessionAndDeletesConnectionKeyAndRestoresOnReconnect(Vertx vertx, VertxTestContext ctx) {
        InMemoryRedisAPI redis = new InMemoryRedisAPI();
        AppConfig config = createConfig("node-1", 30, 3600);
        RedisSessionManager manager = new RedisSessionManager(vertx, config, redis.api());

        manager.createSession("dev-persist", false)
                .compose(session -> {
                    session.addSubscription("telemetry/#", 1);
                    return manager.updateSession(session).map(session);
                })
                .compose(session -> manager.disconnectSession(session).map(session))
                .compose(disconnected -> {
                    ctx.verify(() -> {
                        assertNull(redis.getRaw(RedisSessionManager.CONNECTION_KEY_PREFIX + "dev-persist"),
                                "Connection key must be deleted on persistent disconnect");
                        assertNotNull(redis.getRaw(RedisSessionManager.SESSION_KEY_PREFIX + "dev-persist"),
                                "Session key must remain persisted in Redis");
                    });
                    // Reconnect on a second node sharing the same Redis
                    RedisSessionManager node2Manager = new RedisSessionManager(
                            vertx, createConfig("node-2", 30, 3600), redis.api());
                    return node2Manager.createSession("dev-persist", false);
                })
                .onComplete(ctx.succeeding(restored -> {
                    ctx.verify(() -> {
                        assertTrue(restored.isRestored(), "Restored session should be flagged as restored");
                        assertEquals("node-2", restored.getNodeId());
                        assertEquals(1, restored.getSubscriptions().get("telemetry/#"));
                        String connVal = redis.getRaw(RedisSessionManager.CONNECTION_KEY_PREFIX + "dev-persist");
                        assertEquals("node-2:" + restored.getConnectionId(), connVal);
                    });
                    ctx.completeNow();
                }));
    }

    @Test
    void refreshConnectionTtlKeepsKeyAliveBeyondKeepAliveMaxTimesTwoAndThrottles(Vertx vertx, VertxTestContext ctx) {
        InMemoryRedisAPI redis = new InMemoryRedisAPI();
        // keepAliveMax = 2 -> connection TTL = 4 seconds
        AppConfig config = createConfig("node-1", 2, 3600);
        RedisSessionManager manager = new RedisSessionManager(vertx, config, redis.api());

        manager.createSession("long-lived", false)
                .compose(session -> {
                    int evalsBefore = redis.getEvalCount();

                    // Immediate rapid refresh should be throttled (no Redis EVAL call)
                    return manager.refreshConnectionTtl(session)
                            .compose(v -> {
                                ctx.verify(() -> assertEquals(evalsBefore, redis.getEvalCount(),
                                        "Immediate refresh should be throttled"));

                                // Simulate 3 seconds elapsed (within 4s TTL) and reset throttle timestamp
                                redis.advanceClockMillis(3000);
                                session.setLastConnectionRefreshMillis(System.currentTimeMillis() - 5000);
                                return manager.refreshConnectionTtl(session);
                            })
                            .compose(v -> {
                                // Advance another 3 seconds (total 6s > keepAliveMax * 2 = 4s)
                                redis.advanceClockMillis(3000);
                                return manager.isClientConnected("long-lived");
                            });
                })
                .onComplete(ctx.succeeding(stillConnected -> {
                    ctx.verify(() -> assertTrue(stillConnected,
                            "Connection key should remain alive beyond keepAliveMax * 2 via PINGREQ refresh"));
                    ctx.completeNow();
                }));
    }

    @Test
    void epochCompareAndDeleteDoesNotEvictNewerConnectionAndKickCarriesSupersededConnectionId(Vertx vertx, VertxTestContext ctx) {
        InMemoryRedisAPI redis = new InMemoryRedisAPI();
        AppConfig node1Config = createConfig("node-1", 30, 3600);
        AppConfig node2Config = createConfig("node-2", 30, 3600);
        RedisSessionManager node1 = new RedisSessionManager(vertx, node1Config, redis.api());
        RedisSessionManager node2 = new RedisSessionManager(vertx, node2Config, redis.api());

        AtomicReference<JsonObject> localKick = new AtomicReference<>();
        vertx.eventBus().<JsonObject>consumer("mqtt.disconnect.dup-client", msg -> localKick.set(msg.body()));

        node1.createSession("dup-client", false)
                .compose(oldSession -> {
                    String oldConnId = oldSession.getConnectionId();
                    // Verify getClientNode extracts only nodeId from <nodeId>:<connectionId>
                    return node1.getClientNode("dup-client")
                            .compose(optNode -> {
                                ctx.verify(() -> assertEquals("node-1", optNode.orElse(null)));
                                // Node 2 forces disconnect of client currently on Node 1
                                return node2.forceDisconnect("dup-client");
                            })
                            .compose(v -> {
                                ctx.verify(() -> {
                                    List<String> kicks = redis.getPublishedMessages("dynamq:cluster:kick");
                                    assertEquals(1, kicks.size());
                                    JsonObject kickJson = new JsonObject(kicks.get(0));
                                    assertEquals("dup-client", kickJson.getString("clientId"));
                                    assertEquals(oldConnId, kickJson.getString("connectionId"));
                                    assertEquals("node-1", kickJson.getString("targetNode"));
                                });
                                // Node 2 creates the new session with a new epoch
                                return node2.createSession("dup-client", false);
                            })
                            .compose(newSession -> {
                                // Delayed old session release on Node 1 must NOT delete Node 2's connection key
                                return node1.releaseConnection("dup-client", oldConnId)
                                        .compose(v -> node2.isClientConnected("dup-client"))
                                        .map(connected -> {
                                            ctx.verify(() -> {
                                                assertTrue(connected, "New connection key must survive old epoch release");
                                                assertEquals("node-2:" + newSession.getConnectionId(),
                                                        redis.getRaw(RedisSessionManager.CONNECTION_KEY_PREFIX + "dup-client"));
                                            });
                                            return newSession;
                                        });
                            });
                })
                .onComplete(ctx.succeeding(v -> ctx.completeNow()));
    }

    @Test
    void atomicLuaOwnershipRejectsCrossUserRestoreAndCleanDeleteWithoutMutatingState(Vertx vertx, VertxTestContext ctx) {
        InMemoryRedisAPI redis = new InMemoryRedisAPI();
        AppConfig config = createConfig("node-1", 30, 3600);
        RedisSessionManager manager = new RedisSessionManager(vertx, config, redis.api());

        String clientId = "redis-owned-client";
        manager.createSession(clientId, false, "alice")
                .compose(session -> {
                    session.addSubscription("alice/secret/#", 1);
                    return manager.updateSession(session)
                            .compose(v -> manager.saveInboundQoS2(clientId, 42))
                            .compose(v -> manager.disconnectSession(session));
                })
                .compose(v -> manager.createSession(clientId, false, "bob")
                        .transform(ar -> {
                            ctx.verify(() -> {
                                assertTrue(ar.failed(), "Bob must not restore Alice's session");
                                assertInstanceOf(SessionOwnershipException.class, ar.cause());
                            });
                            return io.vertx.core.Future.succeededFuture();
                        }))
                .compose(v -> manager.createSession(clientId, true, "bob")
                        .transform(ar -> {
                            ctx.verify(() -> {
                                assertTrue(ar.failed(), "Bob must not wipe Alice's session with cleanSession=true");
                                assertInstanceOf(SessionOwnershipException.class, ar.cause());
                                // Verify Alice's Redis session and inbound QoS 2 keys are still intact
                                assertNotNull(redis.getRaw(RedisSessionManager.SESSION_KEY_PREFIX + clientId));
                                assertTrue(redis.getSetMembers("dynamq:inbound:qos2:" + clientId).contains("42"));
                            });
                            return io.vertx.core.Future.succeededFuture();
                        }))
                .compose(v -> manager.createSession(clientId, false, "alice"))
                .compose(restored -> {
                    ctx.verify(() -> {
                        assertTrue(restored.isRestored());
                        assertEquals("alice", restored.getUsername());
                        assertEquals(1, restored.getSubscriptions().get("alice/secret/#"));
                        assertTrue(restored.getInboundQoS2().contains(42));
                    });
                    return manager.createSession(clientId, true, "alice");
                })
                .onComplete(ctx.succeeding(fresh -> {
                    ctx.verify(() -> {
                        assertFalse(fresh.isRestored());
                        assertEquals("alice", fresh.getUsername());
                        assertTrue(fresh.getSubscriptions().isEmpty());
                        assertTrue(fresh.getInboundQoS2().isEmpty());
                    });
                    ctx.completeNow();
                }));
    }

    @Test
    void rejectsLegacyPersistedSessionWithNullOrBlankUsernameInRedis(Vertx vertx, VertxTestContext ctx) {
        InMemoryRedisAPI redis = new InMemoryRedisAPI();
        AppConfig config = createConfig("node-1", 30, 3600);
        RedisSessionManager manager = new RedisSessionManager(vertx, config, redis.api());

        // Seed legacy session with null username via unauthenticated 2-arg createSession
        manager.createSession("legacy-redis-1", false)
                .compose(v -> manager.createSession("legacy-redis-1", false, "alice")
                        .transform(ar -> {
                            ctx.verify(() -> {
                                assertTrue(ar.failed());
                                assertInstanceOf(SessionOwnershipException.class, ar.cause());
                            });
                            return io.vertx.core.Future.succeededFuture();
                        }))
                .compose(v -> manager.createSession("legacy-redis-1", true, "alice")
                        .transform(ar -> {
                            ctx.verify(() -> {
                                assertTrue(ar.failed());
                                assertInstanceOf(SessionOwnershipException.class, ar.cause());
                                assertNotNull(redis.getRaw(RedisSessionManager.SESSION_KEY_PREFIX + "legacy-redis-1"));
                            });
                            return io.vertx.core.Future.succeededFuture();
                        }))
                .compose(v -> manager.isSessionOwnedBy("legacy-redis-1", "alice"))
                .onComplete(ctx.succeeding(owned -> {
                    ctx.verify(() -> assertFalse(owned));
                    ctx.completeNow();
                }));
    }

    @Test
    void isSessionOwnedByReadsAuthoritativeRedisStateAcrossNodes(Vertx vertx, VertxTestContext ctx) {
        InMemoryRedisAPI redis = new InMemoryRedisAPI();
        RedisSessionManager node1 = new RedisSessionManager(vertx, createConfig("node-1", 30, 3600), redis.api());
        RedisSessionManager node2 = new RedisSessionManager(vertx, createConfig("node-2", 30, 3600), redis.api());

        node1.createSession("cross-node-client", true, "alice")
                .compose(v -> node2.isSessionOwnedBy("cross-node-client", "bob"))
                .compose(bobOwned -> {
                    ctx.verify(() -> assertFalse(bobOwned));
                    return node2.isSessionOwnedBy("cross-node-client", "alice");
                })
                .onComplete(ctx.succeeding(aliceOwned -> {
                    ctx.verify(() -> assertTrue(aliceOwned));
                    ctx.completeNow();
                }));
    }

    @Test
    void concurrentRedisConnectRaceEnforcesSingleOwnerAtomically(Vertx vertx, VertxTestContext ctx) throws Exception {
        InMemoryRedisAPI redis = new InMemoryRedisAPI();
        RedisSessionManager manager = new RedisSessionManager(vertx, createConfig("node-1", 30, 3600), redis.api());

        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            for (int round = 0; round < 15; round++) {
                String clientId = "redis-race-" + round;
                CountDownLatch ready = new CountDownLatch(threads);
                CountDownLatch start = new CountDownLatch(1);
                AtomicInteger aliceWins = new AtomicInteger();
                AtomicInteger bobWins = new AtomicInteger();
                AtomicInteger ownershipRejects = new AtomicInteger();

                List<java.util.concurrent.Future<?>> tasks = new ArrayList<>();
                for (int i = 0; i < threads; i++) {
                    final String user = (i % 2 == 0) ? "alice" : "bob";
                    final boolean clean = (i % 4 == 0);
                    tasks.add(pool.submit(() -> {
                        ready.countDown();
                        try {
                            start.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                        io.vertx.core.Future<ClientSession> res = manager.createSession(clientId, clean, user);
                        if (res.succeeded()) {
                            if ("alice".equals(user)) {
                                aliceWins.incrementAndGet();
                            } else {
                                bobWins.incrementAndGet();
                            }
                        } else if (res.cause() instanceof SessionOwnershipException) {
                            ownershipRejects.incrementAndGet();
                        }
                    }));
                }

                assertTrue(ready.await(5, TimeUnit.SECONDS));
                start.countDown();
                for (java.util.concurrent.Future<?> t : tasks) {
                    t.get(5, TimeUnit.SECONDS);
                }

                assertTrue((aliceWins.get() > 0 && bobWins.get() == 0)
                                || (bobWins.get() > 0 && aliceWins.get() == 0),
                        "Both users claimed " + clientId + ": alice=" + aliceWins.get() + ", bob=" + bobWins.get());
                assertEquals(threads / 2, ownershipRejects.get());
            }
            ctx.completeNow();
        } finally {
            pool.shutdownNow();
        }
    }
}
