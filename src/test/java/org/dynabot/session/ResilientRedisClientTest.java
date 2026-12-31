package org.dynabot.session;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import io.vertx.redis.client.Command;
import io.vertx.redis.client.RedisOptions;
import io.vertx.redis.client.Request;
import org.dynabot.config.AppConfig;
import org.dynabot.testutil.FakeRedisSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(VertxExtension.class)
class ResilientRedisClientTest {

    @Test
    void exceptionHandlerClearsApiAndReconnects(Vertx vertx, VertxTestContext testContext) throws Throwable {
        List<FakeRedisSupport.ControllableRedisConnection> connections = new CopyOnWriteArrayList<>();
        AtomicInteger connectCalls = new AtomicInteger(0);

        ResilientRedisClient client = new ResilientRedisClient(
                vertx,
                new RedisOptions().setConnectionString("redis://localhost:6379"),
                () -> Future.succeededFuture(FakeRedisSupport.fakeRedisClient(() -> {
                    connectCalls.incrementAndGet();
                    FakeRedisSupport.ControllableRedisConnection conn = new FakeRedisSupport.ControllableRedisConnection();
                    connections.add(conn);
                    return Future.succeededFuture(conn.connection());
                }, null)),
                50L,
                500L,
                5);

        assertTrue(client.isConnected(), "Initial connection should be established");
        assertEquals(1, connectCalls.get());
        assertNotNull(client.api());

        // Trigger exceptionHandler disconnect
        connections.get(0).triggerException(new RuntimeException("connection reset"));

        // Immediately after disconnect, api must be cleared so isConnected() is false
        assertFalse(client.isConnected(), "exceptionHandler must clear api before reconnecting");
        assertNull(client.api());

        // Wait for reconnect timer (50ms backoff)
        vertx.setTimer(250, id -> testContext.verify(() -> {
            assertTrue(connectCalls.get() >= 2, "Client should have reconnected after exception");
            assertTrue(client.isConnected(), "Client should be connected again after reconnect");
            assertNotNull(client.api());
            client.close();
            testContext.completeNow();
        }));

        assertTrue(testContext.awaitCompletion(5, TimeUnit.SECONDS));
    }

    @Test
    void endHandlerClearsApiAndReconnects(Vertx vertx, VertxTestContext testContext) throws Throwable {
        List<FakeRedisSupport.ControllableRedisConnection> connections = new CopyOnWriteArrayList<>();
        AtomicInteger connectCalls = new AtomicInteger(0);

        ResilientRedisClient client = new ResilientRedisClient(
                vertx,
                new RedisOptions().setConnectionString("redis://localhost:6379"),
                () -> Future.succeededFuture(FakeRedisSupport.fakeRedisClient(() -> {
                    connectCalls.incrementAndGet();
                    FakeRedisSupport.ControllableRedisConnection conn = new FakeRedisSupport.ControllableRedisConnection();
                    connections.add(conn);
                    return Future.succeededFuture(conn.connection());
                }, null)),
                50L,
                500L,
                5);

        assertTrue(client.isConnected());
        assertEquals(1, connectCalls.get());

        // Trigger endHandler disconnect
        connections.get(0).triggerEnd();

        // Immediately after end, api must be cleared so isConnected() is false
        assertFalse(client.isConnected(), "endHandler must clear api before reconnecting");
        assertNull(client.api());

        vertx.setTimer(250, id -> testContext.verify(() -> {
            assertTrue(connectCalls.get() >= 2, "Client should have reconnected after endHandler");
            assertTrue(client.isConnected(), "Client should be connected again after endHandler reconnect");
            assertNotNull(client.api());
            client.close();
            testContext.completeNow();
        }));

        assertTrue(testContext.awaitCompletion(5, TimeUnit.SECONDS));
    }

    @Test
    void getSharedReturnsSingleManagedInstancePerVertx(Vertx vertx) {
        AppConfig config = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(new JsonObject()
                .put("redis", new JsonObject()
                        .put("enabled", true)
                        .put("host", "127.0.0.1")
                        .put("port", 1))));

        try {
            ResilientRedisClient first = ResilientRedisClient.getShared(vertx, config);
            ResilientRedisClient second = ResilientRedisClient.getShared(vertx, config);

            assertSame(first, second, "getShared must return the same ResilientRedisClient per Vertx instance");
        } finally {
            ResilientRedisClient.closeShared(vertx);
        }
    }

    @Test
    void unlimitedReconnectRecoversAfterMoreThanTenConsecutiveFailures(Vertx vertx, VertxTestContext testContext)
            throws Throwable {
        AtomicInteger connectCalls = new AtomicInteger(0);
        int failuresBeforeRecovery = 12;

        ResilientRedisClient client = new ResilientRedisClient(
                vertx,
                new RedisOptions().setConnectionString("redis://localhost:6379"),
                () -> {
                    int attempt = connectCalls.incrementAndGet();
                    if (attempt <= failuresBeforeRecovery) {
                        return Future.failedFuture(new RuntimeException("Redis unreachable attempt " + attempt));
                    }
                    FakeRedisSupport.ControllableRedisConnection conn = new FakeRedisSupport.ControllableRedisConnection();
                    return Future.succeededFuture(FakeRedisSupport.fakeRedisClient(
                            () -> Future.succeededFuture(conn.connection()), null));
                },
                5L,
                15L,
                ResilientRedisClient.UNLIMITED_RECONNECT_RETRIES);

        assertFalse(client.isConnected(), "Client should not be connected during initial failures");

        long pollTimer = vertx.setPeriodic(25, id -> {
            if (client.isConnected() && connectCalls.get() > failuresBeforeRecovery) {
                vertx.cancelTimer(id);
                testContext.verify(() -> {
                    assertTrue(connectCalls.get() >= failuresBeforeRecovery + 1,
                            "Must retry past 10 consecutive failures and recover");
                    assertNotNull(client.api());
                    assertEquals(0, client.getReconnectAttempts(),
                            "Reconnect attempts must reset after successful recovery");
                    client.close();
                    testContext.completeNow();
                });
            }
        });

        try {
            assertTrue(testContext.awaitCompletion(5, TimeUnit.SECONDS),
                    "Client did not recover after >10 failures (attempts=" + connectCalls.get() + ")");
        } finally {
            vertx.cancelTimer(pollTimer);
            client.close();
        }
    }

    @Test
    void sharedPubSubReconnectsOnEndAndExceptionResubscribesAllAndDeliversMessages(
            Vertx vertx, VertxTestContext testContext) throws Throwable {
        List<FakeRedisSupport.ControllableRedisConnection> pubSubConns = new CopyOnWriteArrayList<>();
        AtomicInteger pubSubClientCloses = new AtomicInteger(0);

        ResilientRedisClient client = new ResilientRedisClient(
                vertx,
                new RedisOptions().setConnectionString("redis://localhost:6379"),
                () -> Future.succeededFuture(FakeRedisSupport.fakeRedisClient(
                        () -> Future.succeededFuture(new FakeRedisSupport.ControllableRedisConnection().connection()),
                        null)),
                () -> Future.succeededFuture(FakeRedisSupport.fakeRedisClient(() -> {
                    FakeRedisSupport.ControllableRedisConnection conn = new FakeRedisSupport.ControllableRedisConnection();
                    pubSubConns.add(conn);
                    return Future.succeededFuture(conn.connection());
                }, pubSubClientCloses::incrementAndGet)),
                10L,
                30L,
                ResilientRedisClient.UNLIMITED_RECONNECT_RETRIES);

        List<String> alphaMessages = new CopyOnWriteArrayList<>();
        List<String> betaMessages = new CopyOnWriteArrayList<>();
        AtomicInteger alphaReconnects = new AtomicInteger(0);
        AtomicInteger betaReconnects = new AtomicInteger(0);

        ResilientRedisClient.PubSubRegistration regAlpha = client.subscribe(
                "ch:alpha", (ch, payload) -> alphaMessages.add(payload), alphaReconnects::incrementAndGet);
        ResilientRedisClient.PubSubRegistration regBeta = client.subscribe(
                "ch:beta", (ch, payload) -> betaMessages.add(payload), betaReconnects::incrementAndGet);

        assertEquals(1, pubSubConns.size(), "Both channels must share a single Pub/Sub connection");
        FakeRedisSupport.ControllableRedisConnection firstConn = pubSubConns.get(0);
        assertTrue(firstConn.hasEndHandler(), "Shared Pub/Sub connection must register endHandler");
        assertTrue(firstConn.hasExceptionHandler(), "Shared Pub/Sub connection must register exceptionHandler");
        assertEquals(0, alphaReconnects.get(), "Initial subscribe must not invoke reconnect callback");
        assertEquals(0, betaReconnects.get(), "Initial subscribe must not invoke reconnect callback");

        // Trigger endHandler disconnect
        firstConn.triggerEnd();
        assertTrue(firstConn.isClosed(), "Stale Pub/Sub connection must be closed on endHandler");
        assertEquals(1, pubSubClientCloses.get(), "Stale Pub/Sub client must be closed on endHandler");
        assertFalse(client.isPubSubConnected());

        vertx.setTimer(100, id1 -> testContext.verify(() -> {
            assertEquals(2, pubSubConns.size(), "Shared Pub/Sub must reconnect after endHandler");
            FakeRedisSupport.ControllableRedisConnection secondConn = pubSubConns.get(1);
            assertTrue(client.isPubSubConnected());

            // Verify all registered channels were resubscribed in a single SUBSCRIBE command
            List<Request> subRequests = secondConn.getSentRequests().stream()
                    .filter(r -> Command.SUBSCRIBE.equals(r.command()))
                    .toList();
            assertEquals(1, subRequests.size(), "All channels must be resubscribed in one SUBSCRIBE command");
            String subCmd = subRequests.get(0).toString();
            assertTrue(subCmd.contains("ch:alpha") && subCmd.contains("ch:beta"),
                    "Single SUBSCRIBE command must include all registered channels, got: " + subCmd);

            assertEquals(1, alphaReconnects.get());
            assertEquals(1, betaReconnects.get());

            secondConn.triggerMessage("ch:alpha", "after-end-a");
            secondConn.triggerMessage("ch:beta", "after-end-b");
            assertEquals(List.of("after-end-a"), alphaMessages);
            assertEquals(List.of("after-end-b"), betaMessages);

            // Now trigger exceptionHandler disconnect
            secondConn.triggerException(new RuntimeException("socket reset"));
            assertTrue(secondConn.isClosed(), "Stale Pub/Sub connection must be closed on exceptionHandler");
            assertEquals(2, pubSubClientCloses.get(), "Stale Pub/Sub client must be closed on exceptionHandler");

            vertx.setTimer(100, id2 -> testContext.verify(() -> {
                assertEquals(3, pubSubConns.size(), "Shared Pub/Sub must reconnect after exceptionHandler");
                FakeRedisSupport.ControllableRedisConnection thirdConn = pubSubConns.get(2);
                assertEquals(2, alphaReconnects.get());
                assertEquals(2, betaReconnects.get());

                thirdConn.triggerMessage("ch:alpha", "after-exc-a");
                thirdConn.triggerMessage("ch:beta", "after-exc-b");
                assertEquals(List.of("after-end-a", "after-exc-a"), alphaMessages);
                assertEquals(List.of("after-end-b", "after-exc-b"), betaMessages);

                regAlpha.close();
                regBeta.close();
                client.close();
                testContext.completeNow();
            }));
        }));

        assertTrue(testContext.awaitCompletion(5, TimeUnit.SECONDS));
    }

    @Test
    void unregisterIsolatesActiveListenersAndCloseSharedStopsPubSubAndTimers(
            Vertx vertx, VertxTestContext testContext) throws Throwable {
        List<FakeRedisSupport.ControllableRedisConnection> pubSubConns = new CopyOnWriteArrayList<>();
        AtomicInteger pubSubClientCreates = new AtomicInteger(0);
        AtomicInteger pubSubClientCloses = new AtomicInteger(0);
        AtomicInteger failPubSubAfterFirst = new AtomicInteger(0);

        ResilientRedisClient client = new ResilientRedisClient(
                vertx,
                new RedisOptions().setConnectionString("redis://localhost:6379"),
                () -> Future.succeededFuture(FakeRedisSupport.fakeRedisClient(
                        () -> Future.succeededFuture(new FakeRedisSupport.ControllableRedisConnection().connection()),
                        null)),
                () -> {
                    int n = pubSubClientCreates.incrementAndGet();
                    if (failPubSubAfterFirst.get() > 0 && n > 1) {
                        return Future.failedFuture(new RuntimeException("Redis down"));
                    }
                    return Future.succeededFuture(FakeRedisSupport.fakeRedisClient(() -> {
                        FakeRedisSupport.ControllableRedisConnection conn = new FakeRedisSupport.ControllableRedisConnection();
                        pubSubConns.add(conn);
                        return Future.succeededFuture(conn.connection());
                    }, pubSubClientCloses::incrementAndGet));
                },
                50L,
                100L,
                ResilientRedisClient.UNLIMITED_RECONNECT_RETRIES);

        ResilientRedisClient.registerShared(vertx, client);

        List<String> shared1 = new CopyOnWriteArrayList<>();
        List<String> shared2 = new CopyOnWriteArrayList<>();
        List<String> only = new CopyOnWriteArrayList<>();

        ResilientRedisClient.PubSubRegistration regShared1 = client.subscribe("ch:shared", (c, p) -> shared1.add(p));
        ResilientRedisClient.PubSubRegistration regShared2 = client.subscribe("ch:shared", (c, p) -> shared2.add(p));
        ResilientRedisClient.PubSubRegistration regOnly = client.subscribe("ch:only", (c, p) -> only.add(p));

        FakeRedisSupport.ControllableRedisConnection conn = pubSubConns.get(0);

        // Close regOnly -> UNSUBSCRIBE ch:only, but ch:shared still works
        regOnly.close();
        assertTrue(conn.getSentRequests().stream()
                .anyMatch(r -> Command.UNSUBSCRIBE.equals(r.command()) && r.toString().contains("ch:only")),
                "Closing sole listener on ch:only must send UNSUBSCRIBE");

        // Close regShared1 -> ch:shared still has regShared2 so must NOT send UNSUBSCRIBE for ch:shared
        regShared1.close();
        assertFalse(conn.getSentRequests().stream()
                .anyMatch(r -> Command.UNSUBSCRIBE.equals(r.command()) && r.toString().contains("ch:shared")),
                "Closing one of two listeners on ch:shared must not UNSUBSCRIBE ch:shared");

        conn.triggerMessage("ch:shared", "still-delivered");
        assertTrue(shared1.isEmpty(), "Closed listener must not receive messages");
        assertEquals(List.of("still-delivered"), shared2, "Remaining listener must continue receiving messages");

        // Arm a reconnect timer by failing reconnects, then call closeShared()
        failPubSubAfterFirst.set(1);
        conn.triggerEnd();
        assertEquals(1, pubSubClientCloses.get());

        ResilientRedisClient.closeShared(vertx);
        int createsAfterClose = pubSubClientCreates.get();

        vertx.setTimer(150, id -> testContext.verify(() -> {
            assertEquals(createsAfterClose, pubSubClientCreates.get(),
                    "closeShared() must cancel pending Pub/Sub reconnect timers");
            assertFalse(client.isPubSubConnected());
            assertFalse(client.isConnected());
            regShared2.close();
            testContext.completeNow();
        }));

        assertTrue(testContext.awaitCompletion(5, TimeUnit.SECONDS));
    }
}
