package org.dynabot.session;

import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.redis.client.*;
import lombok.extern.slf4j.Slf4j;
import org.dynabot.config.AppConfig;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

/**
 * Resilient Redis client with automatic unlimited capped reconnection and a shared
 * Pub/Sub multiplexer.
 * Implements exponential backoff with jitter capped at 30 seconds for reconnection attempts
 * and provides a shared instance per Vert.x runtime to avoid creating excessive Redis pools
 * or Pub/Sub sockets.
 */
@Slf4j
public class ResilientRedisClient {

    /** Non-positive value indicates unlimited reconnect retries with capped backoff. */
    static final int UNLIMITED_RECONNECT_RETRIES = 0;
    private static final long INITIAL_BACKOFF_MS = 1000;
    private static final long MAX_BACKOFF_MS = 30000;

    private static final Map<Vertx, ResilientRedisClient> SHARED_CLIENTS = new ConcurrentHashMap<>();

    /**
     * Closeable registration handle returned by {@link #subscribe(Collection, BiConsumer, Runnable)}.
     * Closing a registration detaches its listener and unsubscribes from channels that no longer
     * have any active listeners.
     */
    public interface PubSubRegistration extends AutoCloseable {
        @Override
        void close();
    }

    private static final class SubscriptionEntry {
        private final Set<String> channels;
        private final BiConsumer<String, String> messageHandler;
        private final Runnable onReconnect;
        private final AtomicBoolean active = new AtomicBoolean(true);

        private SubscriptionEntry(Set<String> channels, BiConsumer<String, String> messageHandler,
                Runnable onReconnect) {
            this.channels = channels;
            this.messageHandler = messageHandler;
            this.onReconnect = onReconnect;
        }
    }

    private final Vertx vertx;
    private final RedisOptions options;
    private final Supplier<Future<Redis>> clientFactory;
    private final Supplier<Future<Redis>> pubSubClientFactory;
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

    // Shared Pub/Sub multiplexer state
    private final Object pubSubLock = new Object();
    private final Map<String, CopyOnWriteArrayList<SubscriptionEntry>> channelListeners = new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<SubscriptionEntry> activeEntries = new CopyOnWriteArrayList<>();
    private final AtomicBoolean pubSubConnecting = new AtomicBoolean(false);
    private final AtomicBoolean pubSubReconnectScheduled = new AtomicBoolean(false);
    private final AtomicBoolean pubSubDisconnected = new AtomicBoolean(false);
    private final AtomicInteger pubSubReconnectAttempts = new AtomicInteger(0);

    private volatile Redis pubSubRedis;
    private volatile RedisConnection pubSubConnection;
    private volatile Long pubSubReconnectTimerId;

    public ResilientRedisClient(Vertx vertx, AppConfig config) {
        this(vertx, buildOptions(config), null, null, INITIAL_BACKOFF_MS, MAX_BACKOFF_MS,
                UNLIMITED_RECONNECT_RETRIES);
    }

    ResilientRedisClient(Vertx vertx, RedisOptions options, Supplier<Future<Redis>> clientFactory,
            long initialBackoffMs, long maxBackoffMs, int maxReconnectRetries) {
        this(vertx, options, clientFactory, null, initialBackoffMs, maxBackoffMs, maxReconnectRetries);
    }

    ResilientRedisClient(Vertx vertx, RedisOptions options, Supplier<Future<Redis>> clientFactory,
            Supplier<Future<Redis>> pubSubClientFactory,
            long initialBackoffMs, long maxBackoffMs, int maxReconnectRetries) {
        this.vertx = vertx;
        this.options = options;
        this.clientFactory = clientFactory;
        this.pubSubClientFactory = pubSubClientFactory;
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
     * Package-private helper for tests to register a custom shared ResilientRedisClient for a Vert.x instance.
     */
    static void registerShared(Vertx vertx, ResilientRedisClient client) {
        SHARED_CLIENTS.put(vertx, client);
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
     * Subscribe to a single Redis Pub/Sub channel on the shared resilient Pub/Sub connection.
     */
    public PubSubRegistration subscribe(String channel, BiConsumer<String, String> messageHandler) {
        return subscribe(List.of(channel), messageHandler, null);
    }

    /**
     * Subscribe to a single Redis Pub/Sub channel on the shared resilient Pub/Sub connection
     * with an optional callback invoked after automatic reconnection and resubscription.
     */
    public PubSubRegistration subscribe(String channel, BiConsumer<String, String> messageHandler,
            Runnable onReconnect) {
        return subscribe(List.of(channel), messageHandler, onReconnect);
    }

    /**
     * Subscribe to one or more Redis Pub/Sub channels on the shared resilient Pub/Sub connection.
     * Supports multiple listeners per channel and returns a closeable registration handle.
     */
    public PubSubRegistration subscribe(Collection<String> channels, BiConsumer<String, String> messageHandler,
            Runnable onReconnect) {
        Objects.requireNonNull(messageHandler, "messageHandler must not be null");
        if (closed.get() || channels == null || channels.isEmpty()) {
            return () -> { };
        }

        Set<String> normalized = new LinkedHashSet<>();
        for (String channel : channels) {
            if (channel != null && !channel.isBlank()) {
                normalized.add(channel);
            }
        }
        if (normalized.isEmpty()) {
            return () -> { };
        }

        Set<String> channelSet = Collections.unmodifiableSet(normalized);
        SubscriptionEntry entry = new SubscriptionEntry(channelSet, messageHandler, onReconnect);
        List<String> newlyAddedChannels = new ArrayList<>();
        RedisConnection existingConn;

        synchronized (pubSubLock) {
            if (closed.get()) {
                return () -> { };
            }
            activeEntries.add(entry);
            for (String ch : channelSet) {
                CopyOnWriteArrayList<SubscriptionEntry> listeners = channelListeners.get(ch);
                if (listeners == null) {
                    listeners = new CopyOnWriteArrayList<>();
                    channelListeners.put(ch, listeners);
                    newlyAddedChannels.add(ch);
                }
                listeners.add(entry);
            }
            existingConn = pubSubConnection;
        }

        if (existingConn != null) {
            if (!newlyAddedChannels.isEmpty()) {
                RedisAPI.api(existingConn).subscribe(newlyAddedChannels)
                        .onSuccess(v -> log.info("Subscribed to Redis Pub/Sub channel(s): {}", newlyAddedChannels))
                        .onFailure(err -> {
                            log.error("Failed to subscribe to Redis Pub/Sub channel(s) {}: {}",
                                    newlyAddedChannels, err.getMessage());
                            handlePubSubDisconnect(existingConn);
                        });
            }
        } else {
            connectPubSub();
        }

        return () -> unregister(entry);
    }

    private void unregister(SubscriptionEntry entry) {
        if (!entry.active.compareAndSet(true, false)) {
            return;
        }

        List<String> channelsToUnsubscribe = new ArrayList<>();
        RedisConnection existingConn;

        synchronized (pubSubLock) {
            activeEntries.remove(entry);
            for (String ch : entry.channels) {
                CopyOnWriteArrayList<SubscriptionEntry> listeners = channelListeners.get(ch);
                if (listeners != null) {
                    listeners.remove(entry);
                    if (listeners.isEmpty()) {
                        channelListeners.remove(ch);
                        channelsToUnsubscribe.add(ch);
                    }
                }
            }
            existingConn = pubSubConnection;
        }

        if (!channelsToUnsubscribe.isEmpty() && existingConn != null && !closed.get()) {
            RedisAPI.api(existingConn).unsubscribe(channelsToUnsubscribe)
                    .onSuccess(v -> log.debug("Unsubscribed from Redis Pub/Sub channel(s): {}", channelsToUnsubscribe))
                    .onFailure(err -> log.debug("Error unsubscribing from Redis Pub/Sub channel(s) {}: {}",
                            channelsToUnsubscribe, err.getMessage()));
        }
    }

    /**
     * Create a dedicated Redis connection for Pub/Sub subscriptions.
     * Prefer {@link #subscribe(Collection, BiConsumer, Runnable)} for managed resilient Pub/Sub.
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
     * Check if the shared Pub/Sub connection is currently connected.
     */
    public boolean isPubSubConnected() {
        return pubSubConnection != null && !closed.get();
    }

    /**
     * Package-private hook for constructing RedisAPI from a Redis client (overridable in tests).
     */
    RedisAPI createRedisApi(Redis client) {
        return RedisAPI.api(client);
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
                    api = createRedisApi(client);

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
                            RedisConnection conn = ar.result();
                            connection = conn;
                            reconnectAttempts.set(0);
                            reconnectScheduled.set(false);
                            log.info("Redis connected successfully");

                            conn.exceptionHandler(e -> {
                                log.error("Redis connection error: {}", e.getMessage());
                                handleDisconnect(conn);
                            });
                            conn.endHandler(v -> {
                                log.warn("Redis connection closed");
                                handleDisconnect(conn);
                            });
                        } else {
                            log.error("Redis monitor connection failed: {}", ar.cause().getMessage());
                            handleDisconnect(null);
                        }
                    });
                })
                .onFailure(err -> {
                    connecting.set(false);
                    log.error("Redis connection failed: {}", err.getMessage());
                    handleDisconnect(null);
                });
    }

    private void handleDisconnect(RedisConnection failedConn) {
        if (failedConn != null && connection != failedConn) {
            return;
        }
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

    private Future<Redis> createPubSubRedisClient() {
        if (pubSubClientFactory != null) {
            return pubSubClientFactory.get();
        }
        if (clientFactory != null) {
            return clientFactory.get();
        }
        Promise<Redis> promise = Promise.promise();
        try {
            RedisOptions pubSubOptions = new RedisOptions()
                    .setConnectionString(options.getEndpoint());
            Redis client = Redis.createClient(vertx, pubSubOptions);
            promise.complete(client);
        } catch (Exception e) {
            promise.fail(e);
        }
        return promise.future();
    }

    /**
     * Connect the shared Pub/Sub Redis client and subscribe to all registered channels.
     */
    private void connectPubSub() {
        if (closed.get() || activeEntries.isEmpty() || !pubSubConnecting.compareAndSet(false, true)) {
            return;
        }

        createPubSubRedisClient()
                .onSuccess(client -> {
                    if (closed.get() || activeEntries.isEmpty()) {
                        pubSubConnecting.set(false);
                        safeCloseClient(client);
                        return;
                    }

                    pubSubRedis = client;
                    client.connect().onComplete(ar -> {
                        pubSubConnecting.set(false);
                        if (closed.get() || activeEntries.isEmpty()) {
                            if (ar.succeeded()) {
                                safeCloseConnection(ar.result());
                            }
                            clearPubSubConnectionState();
                            return;
                        }

                        if (ar.succeeded()) {
                            RedisConnection conn = ar.result();
                            List<String> channels;
                            synchronized (pubSubLock) {
                                if (closed.get() || activeEntries.isEmpty()) {
                                    safeCloseConnection(conn);
                                    clearPubSubConnectionState();
                                    return;
                                }
                                pubSubConnection = conn;
                                channels = new ArrayList<>(channelListeners.keySet());
                            }

                            pubSubReconnectAttempts.set(0);
                            pubSubReconnectScheduled.set(false);

                            conn.handler(this::dispatchPubSubMessage);
                            conn.exceptionHandler(e -> {
                                log.error("Redis Pub/Sub connection error: {}", e.getMessage());
                                handlePubSubDisconnect(conn);
                            });
                            conn.endHandler(v -> {
                                log.warn("Redis Pub/Sub connection closed");
                                handlePubSubDisconnect(conn);
                            });

                            if (channels.isEmpty()) {
                                pubSubDisconnected.set(false);
                                return;
                            }

                            boolean isReconnect = pubSubDisconnected.getAndSet(false);
                            RedisAPI.api(conn).subscribe(channels)
                                    .onSuccess(v -> {
                                        log.info("Subscribed to {} Redis Pub/Sub channel(s): {}",
                                                channels.size(), channels);
                                        if (isReconnect) {
                                            invokeReconnectCallbacks();
                                        }
                                    })
                                    .onFailure(err -> {
                                        log.error("Failed to subscribe to Redis Pub/Sub channels {}: {}",
                                                channels, err.getMessage());
                                        if (isReconnect) {
                                            pubSubDisconnected.set(true);
                                        }
                                        handlePubSubDisconnect(conn);
                                    });
                        } else {
                            log.error("Redis Pub/Sub connection failed: {}", ar.cause().getMessage());
                            handlePubSubDisconnect(null);
                        }
                    });
                })
                .onFailure(err -> {
                    pubSubConnecting.set(false);
                    log.error("Redis Pub/Sub client creation failed: {}", err.getMessage());
                    handlePubSubDisconnect(null);
                });
    }

    private void dispatchPubSubMessage(Response message) {
        if (message == null || message.size() < 3) {
            return;
        }
        Response typeResp = message.get(0);
        if (typeResp == null || !"message".equals(typeResp.toString())) {
            return;
        }
        Response channelResp = message.get(1);
        Response payloadResp = message.get(2);
        if (channelResp == null || payloadResp == null) {
            return;
        }

        String channel = channelResp.toString();
        String payload = payloadResp.toString();

        List<SubscriptionEntry> listeners = channelListeners.get(channel);
        if (listeners == null || listeners.isEmpty()) {
            return;
        }

        for (SubscriptionEntry entry : listeners) {
            if (!entry.active.get()) {
                continue;
            }
            try {
                entry.messageHandler.accept(channel, payload);
            } catch (Exception e) {
                log.error("Error handling Redis Pub/Sub message on channel {}: {}", channel, e.getMessage(), e);
            }
        }
    }

    private void invokeReconnectCallbacks() {
        for (SubscriptionEntry entry : activeEntries) {
            if (!entry.active.get() || entry.onReconnect == null) {
                continue;
            }
            try {
                entry.onReconnect.run();
            } catch (Exception e) {
                log.error("Error executing Redis Pub/Sub reconnect callback for channels {}: {}",
                        entry.channels, e.getMessage(), e);
            }
        }
    }

    private void handlePubSubDisconnect(RedisConnection failedConn) {
        synchronized (pubSubLock) {
            if (failedConn != null && pubSubConnection != failedConn) {
                return;
            }
        }
        pubSubDisconnected.set(true);
        clearPubSubConnectionState();
        if (!closed.get() && !activeEntries.isEmpty()) {
            schedulePubSubReconnect();
        }
    }

    private void clearPubSubConnectionState() {
        RedisConnection oldConn;
        Redis oldRedis;
        synchronized (pubSubLock) {
            oldConn = pubSubConnection;
            oldRedis = pubSubRedis;
            pubSubConnection = null;
            pubSubRedis = null;
        }
        safeCloseConnection(oldConn);
        safeCloseClient(oldRedis);
    }

    private void safeCloseConnection(RedisConnection conn) {
        if (conn != null) {
            try {
                conn.close();
            } catch (Exception e) {
                log.debug("Error closing stale Redis Pub/Sub connection: {}", e.getMessage());
            }
        }
    }

    private void safeCloseClient(Redis client) {
        if (client != null) {
            try {
                client.close();
            } catch (Exception e) {
                log.debug("Error closing stale Redis Pub/Sub client: {}", e.getMessage());
            }
        }
    }

    private long computeBackoffDelay(int attempts) {
        long shift = Math.min(Math.max(attempts - 1, 0), 30);
        long backoff = Math.min(initialBackoffMs * (1L << shift), maxBackoffMs);
        long jitter = (long) (backoff * 0.2 * ThreadLocalRandom.current().nextDouble());
        return Math.max(1L, backoff + jitter);
    }

    /**
     * Schedule a reconnection attempt with exponential backoff
     */
    private void scheduleReconnect() {
        if (closed.get() || !reconnectScheduled.compareAndSet(false, true)) {
            return;
        }

        int attempts = reconnectAttempts.incrementAndGet();

        if (maxReconnectRetries > 0 && attempts > maxReconnectRetries) {
            reconnectScheduled.set(false);
            log.error("Redis: Max reconnection attempts ({}) exceeded", maxReconnectRetries);
            return;
        }

        long delay = computeBackoffDelay(attempts);

        log.info("Redis: Scheduling reconnect attempt {} in {}ms", attempts, delay);

        long timerId = vertx.setTimer(delay, id -> {
            reconnectTimerId = null;
            reconnectScheduled.set(false);
            if (!closed.get() && api == null) {
                connect();
            }
        });
        reconnectTimerId = timerId;
        if (closed.get()) {
            vertx.cancelTimer(timerId);
            reconnectTimerId = null;
        }
    }

    /**
     * Schedule a shared Pub/Sub reconnection attempt with exponential backoff
     */
    private void schedulePubSubReconnect() {
        if (closed.get() || activeEntries.isEmpty() || !pubSubReconnectScheduled.compareAndSet(false, true)) {
            return;
        }

        int attempts = pubSubReconnectAttempts.incrementAndGet();

        if (maxReconnectRetries > 0 && attempts > maxReconnectRetries) {
            pubSubReconnectScheduled.set(false);
            log.error("Redis Pub/Sub: Max reconnection attempts ({}) exceeded", maxReconnectRetries);
            return;
        }

        long delay = computeBackoffDelay(attempts);

        log.info("Redis Pub/Sub: Scheduling reconnect attempt {} in {}ms", attempts, delay);

        long timerId = vertx.setTimer(delay, id -> {
            pubSubReconnectTimerId = null;
            pubSubReconnectScheduled.set(false);
            if (!closed.get() && !activeEntries.isEmpty() && pubSubConnection == null) {
                connectPubSub();
            }
        });
        pubSubReconnectTimerId = timerId;
        if (closed.get()) {
            vertx.cancelTimer(timerId);
            pubSubReconnectTimerId = null;
        }
    }

    /**
     * Close the Redis command and shared Pub/Sub connections and cancel any pending reconnect timers.
     */
    public Future<Void> close() {
        closed.set(true);
        Long timerId = reconnectTimerId;
        if (timerId != null) {
            vertx.cancelTimer(timerId);
            reconnectTimerId = null;
        }
        reconnectScheduled.set(false);

        Long pubSubTimerId = pubSubReconnectTimerId;
        if (pubSubTimerId != null) {
            vertx.cancelTimer(pubSubTimerId);
            pubSubReconnectTimerId = null;
        }
        pubSubReconnectScheduled.set(false);

        synchronized (pubSubLock) {
            for (SubscriptionEntry entry : activeEntries) {
                entry.active.set(false);
            }
            activeEntries.clear();
            channelListeners.clear();
        }

        clearConnectionState();
        clearPubSubConnectionState();
        return Future.succeededFuture();
    }

    /**
     * Get reconnection attempt count
     */
    public int getReconnectAttempts() {
        return reconnectAttempts.get();
    }

    /**
     * Get Pub/Sub reconnection attempt count
     */
    public int getPubSubReconnectAttempts() {
        return pubSubReconnectAttempts.get();
    }
}
