package org.dynabot.session;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import io.vertx.redis.client.RedisOptions;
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
}
