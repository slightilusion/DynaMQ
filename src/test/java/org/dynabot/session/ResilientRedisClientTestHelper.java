package org.dynabot.session;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.redis.client.Redis;
import io.vertx.redis.client.RedisAPI;
import io.vertx.redis.client.RedisOptions;
import org.dynabot.testutil.FakeRedisSupport;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * Test helper in org.dynabot.session allowing tests in any package to wire a controllable
 * ResilientRedisClient (backed by FakeRedisSupport.InMemoryRedis and ControllableRedisConnection)
 * as the shared client for a Vert.x instance.
 */
public final class ResilientRedisClientTestHelper {

    private ResilientRedisClientTestHelper() {
    }

    public static final class ControllableClusterRedis {
        public final FakeRedisSupport.InMemoryRedis inMemory = new FakeRedisSupport.InMemoryRedis();
        public final List<FakeRedisSupport.ControllableRedisConnection> commandConnections = new CopyOnWriteArrayList<>();
        public final List<FakeRedisSupport.ControllableRedisConnection> pubSubConnections = new CopyOnWriteArrayList<>();
        public final AtomicInteger commandClientCreates = new AtomicInteger(0);
        public final AtomicInteger commandClientCloses = new AtomicInteger(0);
        public final AtomicInteger pubSubClientCreates = new AtomicInteger(0);
        public final AtomicInteger pubSubClientCloses = new AtomicInteger(0);
        public final ResilientRedisClient client;

        private ControllableClusterRedis(Vertx vertx, long initialBackoffMs, long maxBackoffMs) {
            Supplier<Future<Redis>> commandFactory = () -> {
                commandClientCreates.incrementAndGet();
                return Future.succeededFuture(FakeRedisSupport.fakeRedisClient(() -> {
                    FakeRedisSupport.ControllableRedisConnection conn = new FakeRedisSupport.ControllableRedisConnection();
                    commandConnections.add(conn);
                    return Future.succeededFuture(conn.connection());
                }, commandClientCloses::incrementAndGet));
            };

            Supplier<Future<Redis>> pubSubFactory = () -> {
                pubSubClientCreates.incrementAndGet();
                return Future.succeededFuture(FakeRedisSupport.fakeRedisClient(() -> {
                    FakeRedisSupport.ControllableRedisConnection conn = new FakeRedisSupport.ControllableRedisConnection();
                    pubSubConnections.add(conn);
                    return Future.succeededFuture(conn.connection());
                }, pubSubClientCloses::incrementAndGet));
            };

            this.client = new ResilientRedisClient(
                    vertx,
                    new RedisOptions().setConnectionString("redis://localhost:6379"),
                    commandFactory,
                    pubSubFactory,
                    initialBackoffMs,
                    maxBackoffMs,
                    ResilientRedisClient.UNLIMITED_RECONNECT_RETRIES) {
                @Override
                RedisAPI createRedisApi(Redis ignored) {
                    return inMemory.api();
                }
            };
        }

        public FakeRedisSupport.ControllableRedisConnection latestPubSubConnection() {
            if (pubSubConnections.isEmpty()) {
                return null;
            }
            return pubSubConnections.get(pubSubConnections.size() - 1);
        }
    }

    public static ControllableClusterRedis installShared(Vertx vertx, long initialBackoffMs, long maxBackoffMs) {
        ControllableClusterRedis harness = new ControllableClusterRedis(vertx, initialBackoffMs, maxBackoffMs);
        ResilientRedisClient.registerShared(vertx, harness.client);
        return harness;
    }
}
