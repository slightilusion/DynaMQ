package org.dynabot.session;

import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.redis.client.*;
import lombok.extern.slf4j.Slf4j;
import org.dynabot.config.AppConfig;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * Resilient Redis client with automatic reconnection.
 * Implements exponential backoff for reconnection attempts and provides
 * a shared instance per Vert.x runtime to avoid creating excessive Redis pools.
 */
@Slf4j
public class ResilientRedisClient {

    private static final int MAX_RECONNECT_RETRIES = 10;
    private static final long INITIAL_BACKOFF_MS = 1000;
    private static final long MAX_BACKOFF_MS = 30000;

    private static final Map<Vertx, ResilientRedisClient> SHARED_CLIENTS = new ConcurrentHashMap<>();

    private final Vertx vertx;
    private final RedisOptions options;
    private final Supplier<Future<Redis>> clientFactory;
    private final long initialBackoffMs;
    private final long maxBackoffMs;
    private final int maxReconnectRetries;

    private final AtomicBoolean connecting = new AtomicBoolean(false);
    private final AtomicBoolean reconnectScheduled = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicInteger reconnectAttempts = new AtomicInteger(0);

    private volatile Redis redis;
    private volatile RedisConnection connection;
    private volatile RedisAPI api;
    private volatile Long reconnectTimerId;

    public ResilientRedisClient(Vertx vertx, AppConfig config) {
        this(vertx, buildOptions(config), null, INITIAL_BACKOFF_MS, MAX_BACKOFF_MS, MAX_RECONNECT_RETRIES);
    }

    ResilientRedisClient(Vertx vertx, RedisOptions options, Supplier<Future<Redis>> clientFactory,
            long initialBackoffMs, long maxBackoffMs, int maxReconnectRetries) {
        this.vertx = vertx;
        this.options = options;
        this.clientFactory = clientFactory;
        this.initialBackoffMs = initialBackoffMs;
        this.maxBackoffMs = maxBackoffMs;
        this.maxReconnectRetries = maxReconnectRetries;

        connect();
    }

    private static RedisOptions buildOptions(AppConfig config) {
        return new RedisOptions()
                .setConnectionString(config.getRedisConnectionString())
                .setMaxPoolSize(config.getRedisMaxPoolSize())
                .setMaxWaitingHandlers(config.getRedisMaxWaitingHandlers());
    }

    /**
     * Get or create the single shared ResilientRedisClient for a Vert.x instance.
     */
    public static ResilientRedisClient getShared(Vertx vertx, AppConfig config) {
        return SHARED_CLIENTS.computeIfAbsent(vertx, v -> {
            log.info("Creating shared ResilientRedisClient for Vert.x instance");
            return new ResilientRedisClient(v, config);
        });
    }

    /**
     * Close and remove the shared ResilientRedisClient for a Vert.x instance.
     */
    public static Future<Void> closeShared(Vertx vertx) {
        if (vertx == null) {
            return Future.succeededFuture();
        }
        ResilientRedisClient client = SHARED_CLIENTS.remove(vertx);
        if (client != null) {
            return client.close();
        }
        return Future.succeededFuture();
    }

    /**
     * Create a dedicated Redis connection for Pub/Sub subscriptions.
     * Redis Pub/Sub connections enter subscriber mode and cannot be shared with regular command pools.
     */
    public Future<RedisConnection> createPubSubConnection() {
        RedisOptions pubSubOptions = new RedisOptions()
                .setConnectionString(options.getEndpoint());
        return Redis.createClient(vertx, pubSubOptions).connect();
    }

    /**
     * Get the Redis API for executing commands
     */
    public RedisAPI api() {
        return api;
    }

    /**
     * Check if Redis is connected
     */
    public boolean isConnected() {
        return api != null && !closed.get();
    }

    /**
     * Connect to Redis with retry logic
     */
    private void connect() {
        if (closed.get() || !connecting.compareAndSet(false, true)) {
            return;
        }

        createRedisClient()
                .onSuccess(client -> {
                    if (closed.get()) {
                        connecting.set(false);
                        client.close();
                        return;
                    }

                    redis = client;
                    api = RedisAPI.api(client);

                    // Setup connection monitoring
                    client.connect().onComplete(ar -> {
                        connecting.set(false);
                        if (closed.get()) {
                            if (ar.succeeded()) {
                                ar.result().close();
                            }
                            clearConnectionState();
                            return;
                        }

                        if (ar.succeeded()) {
                            connection = ar.result();
                            reconnectAttempts.set(0);
                            reconnectScheduled.set(false);
                            log.info("Redis connected successfully");

                            connection.exceptionHandler(e -> {
                                log.error("Redis connection error: {}", e.getMessage());
                                handleDisconnect();
                            });
                            connection.endHandler(v -> {
                                log.warn("Redis connection closed");
                                handleDisconnect();
                            });
                        } else {
                            log.error("Redis monitor connection failed: {}", ar.cause().getMessage());
                            handleDisconnect();
                        }
                    });
                })
                .onFailure(err -> {
                    connecting.set(false);
                    log.error("Redis connection failed: {}", err.getMessage());
                    handleDisconnect();
                });
    }

    private void handleDisconnect() {
        clearConnectionState();
        if (!closed.get()) {
            scheduleReconnect();
        }
    }

    private void clearConnectionState() {
        RedisConnection oldConn = connection;
        Redis oldRedis = redis;
        api = null;
        connection = null;
        redis = null;

        if (oldConn != null) {
            try {
                oldConn.close();
            } catch (Exception e) {
                log.debug("Error closing stale Redis connection: {}", e.getMessage());
            }
        }
        if (oldRedis != null) {
            try {
                oldRedis.close();
            } catch (Exception e) {
                log.debug("Error closing stale Redis client: {}", e.getMessage());
            }
        }
    }

    private Future<Redis> createRedisClient() {
        if (clientFactory != null) {
            return clientFactory.get();
        }
        Promise<Redis> promise = Promise.promise();
        try {
            Redis client = Redis.createClient(vertx, options);
            promise.complete(client);
        } catch (Exception e) {
            promise.fail(e);
        }
        return promise.future();
    }

    /**
     * Schedule a reconnection attempt with exponential backoff
     */
    private void scheduleReconnect() {
        if (closed.get() || !reconnectScheduled.compareAndSet(false, true)) {
            return;
        }

        int attempts = reconnectAttempts.incrementAndGet();

        if (attempts > maxReconnectRetries) {
            reconnectScheduled.set(false);
            log.error("Redis: Max reconnection attempts ({}) exceeded", maxReconnectRetries);
            return;
        }

        // Calculate backoff with jitter
        long shift = Math.min(attempts - 1, 30);
        long backoff = Math.min(initialBackoffMs * (1L << shift), maxBackoffMs);
        long jitter = (long) (backoff * 0.2 * Math.random());
        long delay = Math.max(1L, backoff + jitter);

        log.info("Redis: Scheduling reconnect attempt {} in {}ms", attempts, delay);

        reconnectTimerId = vertx.setTimer(delay, id -> {
            reconnectTimerId = null;
            reconnectScheduled.set(false);
            if (!closed.get() && api == null) {
                connect();
            }
        });
    }

    /**
     * Close the Redis connection
     */
    public Future<Void> close() {
        closed.set(true);
        Long timerId = reconnectTimerId;
        if (timerId != null) {
            vertx.cancelTimer(timerId);
            reconnectTimerId = null;
        }
        reconnectScheduled.set(false);
        clearConnectionState();
        return Future.succeededFuture();
    }

    /**
     * Get reconnection attempt count
     */
    public int getReconnectAttempts() {
        return reconnectAttempts.get();
    }
}
