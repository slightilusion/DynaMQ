package org.dynabot.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.prometheus.PrometheusMeterRegistry;
import io.vertx.core.AbstractVerticle;
import io.vertx.core.Promise;
import io.vertx.core.http.HttpServer;
import io.vertx.ext.web.Router;
import io.vertx.micrometer.backends.BackendRegistries;
import io.vertx.redis.client.RedisAPI;
import lombok.extern.slf4j.Slf4j;
import org.dynabot.config.AppConfig;
import org.dynabot.health.HealthProbeService;
import org.dynabot.session.ResilientRedisClient;
import org.slf4j.MDC;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Verticle that exposes Prometheus metrics endpoint.
 * Persists cumulative metrics to Redis for cluster-wide tracking and restart
 * resilience.
 */
@Slf4j
public class MetricsVerticle extends AbstractVerticle {

    private static final String METRICS_KEY_PREFIX = "dynamq:metrics:";
    private static final String CLUSTER_START_TIME_KEY = "dynamq:cluster:startTime";

    private HttpServer httpServer;
    private AppConfig appConfig;
    private HealthProbeService healthProbeService;
    private static volatile ResilientRedisClient redisClient;
    private static long startTime = System.currentTimeMillis();

    // Micrometer Counters for monotonic cumulative totals
    private static volatile Counter totalConnectionsCounter;
    private static volatile Counter rejectedConnectionsCounter;
    private static volatile Counter messagesReceivedCounter;
    private static volatile Counter messagesSentCounter;
    private static volatile Counter messagesQos0Counter;
    private static volatile Counter messagesQos1Counter;
    private static volatile Counter messagesQos2Counter;
    private static volatile Counter kafkaPublishSuccessCounter;
    private static volatile Counter kafkaPublishFailedCounter;
    private static volatile Counter messagesDroppedCounter;
    private static volatile Counter backpressureDisconnectsCounter;
    private static volatile Counter retainEvictionsCounter;
    private static volatile Counter rejectedSubscriptionsCounter;
    private static volatile Counter failoverConnectionsCleanedCounter;
    private static volatile Counter failoverLwtPublishedCounter;
    private static volatile Counter kafkaCommandsReceivedCounter;
    private static volatile Counter kafkaCommandsFailedCounter;

    // Micrometer Timers for latency histograms
    private static volatile Timer mqttPublishLatencyTimer;
    private static volatile Timer kafkaPublishLatencyTimer;

    public MetricsVerticle() {
    }

    public MetricsVerticle(HealthProbeService healthProbeService) {
        this.healthProbeService = healthProbeService;
    }

    // Cluster-wide rate calculation (from Redis)
    private static volatile long lastClusterReceived = 0;
    private static volatile long lastClusterSent = 0;
    private static volatile double clusterReceiveRate = 0;
    private static volatile double clusterSendRate = 0;

    // Connection metrics (activeConnections is ephemeral, not persisted)
    private static final AtomicLong activeConnections = new AtomicLong(0);

    // Cached values from Redis (loaded on startup, updated on increment)
    private static final AtomicLong totalConnections = new AtomicLong(0);
    private static final AtomicLong rejectedConnections = new AtomicLong(0);
    private static final AtomicLong messagesReceived = new AtomicLong(0);
    private static final AtomicLong messagesSent = new AtomicLong(0);
    private static final AtomicLong subscriptionCount = new AtomicLong(0);
    private static final AtomicLong messagesQos0 = new AtomicLong(0);
    private static final AtomicLong messagesQos1 = new AtomicLong(0);
    private static final AtomicLong messagesQos2 = new AtomicLong(0);
    private static final AtomicLong kafkaPublishSuccess = new AtomicLong(0);
    private static final AtomicLong kafkaPublishFailed = new AtomicLong(0);
    private static final AtomicLong kafkaBackpressureRejected = new AtomicLong(0);
    private static final AtomicLong messagesDropped = new AtomicLong(0);
    private static final AtomicLong backpressureDisconnects = new AtomicLong(0);
    private static final AtomicLong retainEvictions = new AtomicLong(0);
    private static final AtomicLong rejectedSubscriptions = new AtomicLong(0);
    private static final AtomicLong failoverConnectionsCleaned = new AtomicLong(0);
    private static final AtomicLong failoverLwtPublished = new AtomicLong(0);
    private static final AtomicLong kafkaCommandsReceived = new AtomicLong(0);
    private static final AtomicLong kafkaCommandsFailed = new AtomicLong(0);

    // Rate calculation (ephemeral)
    private static final AtomicLong lastMessagesReceived = new AtomicLong(0);
    private static final AtomicLong lastMessagesSent = new AtomicLong(0);
    private static volatile double receiveRate = 0;
    private static volatile double sendRate = 0;

    @Override
    public void start(Promise<Void> startPromise) {
        appConfig = new AppConfig(config());
        MDC.put("nodeId", appConfig.getNodeName());
        startTime = System.currentTimeMillis();

        if (healthProbeService == null) {
            healthProbeService = HealthProbeService.getShared(vertx, appConfig);
        }

        // Initialize Redis if enabled
        if (appConfig.isRedisEnabled()) {
            initRedis();
        }

        // Get meter registry
        MeterRegistry registry = BackendRegistries.getDefaultNow();

        if (registry == null) {
            log.warn("No meter registry available, metrics disabled");
            startPromise.complete();
            return;
        }

        // Register custom metrics
        registerMetrics(registry);

        // Start rate calculator and flush timer
        vertx.setPeriodic(5000, id -> {
            calculateRates();
            flushMetrics();
        });

        // Create HTTP server for metrics endpoint
        Router router = Router.router(vertx);

        // Health check endpoint
        router.get("/health").handler(ctx -> {
            ctx.response()
                    .putHeader("Content-Type", "application/json")
                    .end("{\"status\":\"UP\"}");
        });

        // Prometheus metrics endpoint
        router.get(appConfig.getMetricsPath()).handler(ctx -> {
            if (registry instanceof PrometheusMeterRegistry) {
                String metrics = ((PrometheusMeterRegistry) registry).scrape();
                ctx.response()
                        .putHeader("Content-Type", "text/plain")
                        .end(metrics);
            } else {
                ctx.response()
                        .setStatusCode(503)
                        .end("Prometheus registry not available");
            }
        });

        // Ready check endpoint (dependency-aware readiness probe)
        router.get("/ready").handler(ctx -> {
            healthProbeService.checkHealth()
                    .onSuccess(report -> {
                        int statusCode = report.isHealthy() ? 200 : 503;
                        ctx.response()
                                .setStatusCode(statusCode)
                                .putHeader("Content-Type", "application/json")
                                .end(report.toJson("READY", appConfig.getKafkaBootstrapServers()).encode());
                    })
                    .onFailure(err -> {
                        ctx.response()
                                .setStatusCode(503)
                                .putHeader("Content-Type", "application/json")
                                .end("{\"status\":\"DOWN\",\"error\":\""
                                        + String.valueOf(err.getMessage()).replace("\"", "'") + "\"}");
                    });
        });

        httpServer = vertx.createHttpServer();
        httpServer.requestHandler(router)
                .listen(appConfig.getMetricsPort())
                .onSuccess(server -> {
                    log.info("Metrics server started on port {}", server.actualPort());
                    startPromise.complete();
                })
                .onFailure(err -> {
                    log.error("Failed to start metrics server", err);
                    startPromise.fail(err);
                });
    }

    private static RedisAPI redis() {
        return redisClient != null ? redisClient.api() : null;
    }

    private void initRedis() {
        try {
            redisClient = ResilientRedisClient.getShared(vertx, appConfig);
            log.info("MetricsVerticle connected to shared ResilientRedisClient - loading persisted metrics");
            loadMetricsFromRedis();
            registerClusterStartTime();
        } catch (Exception e) {
            log.warn("Failed to initialize Redis for metrics: {}", e.getMessage());
        }
    }

    private void loadMetricsFromRedis() {
        // Load all persisted metrics from Redis
        loadMetric("totalConnections", totalConnections);
        loadMetric("rejectedConnections", rejectedConnections);
        loadMetric("messagesReceived", messagesReceived);
        loadMetric("messagesSent", messagesSent);
        loadMetric("messagesQos0", messagesQos0);
        loadMetric("messagesQos1", messagesQos1);
        loadMetric("messagesQos2", messagesQos2);
        loadMetric("kafkaPublishSuccess", kafkaPublishSuccess);
        loadMetric("kafkaPublishFailed", kafkaPublishFailed);
    }

    private void loadMetric(String name, AtomicLong target) {
        RedisAPI api = redis();
        if (api == null)
            return;
        api.get(METRICS_KEY_PREFIX + name)
                .onSuccess(response -> {
                    if (response != null) {
                        try {
                            long value = Long.parseLong(response.toString());
                            target.set(value);
                            log.debug("Loaded metric {} = {}", name, value);
                        } catch (NumberFormatException e) {
                            // ignore
                        }
                    }
                })
                .onFailure(err -> log.debug("Failed to load metric {}: {}", name, err.getMessage()));
    }

    @Override
    public void stop(Promise<Void> stopPromise) {
        if (httpServer != null) {
            httpServer.close()
                    .onComplete(ar -> {
                        log.info("Metrics server stopped");
                        stopPromise.complete();
                    });
        } else {
            stopPromise.complete();
        }
    }

    public static void registerMetrics(MeterRegistry registry) {
        // Point-in-time state gauges
        Gauge.builder("dynamq.connections.active", activeConnections, AtomicLong::get)
                .description("Current number of active MQTT connections")
                .register(registry);
        Gauge.builder("dynamq.subscriptions.count", subscriptionCount, AtomicLong::get)
                .description("Current number of active subscriptions")
                .register(registry);
        // Monotonic cumulative counters
        totalConnectionsCounter = Counter.builder("dynamq.connections.total")
                .description("Total number of MQTT connections since startup")
                .register(registry);
        rejectedConnectionsCounter = Counter.builder("dynamq.connections.rejected")
                .description("Total number of rejected connections")
                .register(registry);
        messagesReceivedCounter = Counter.builder("dynamq.messages.received.total")
                .description("Total number of messages received")
                .register(registry);
        messagesSentCounter = Counter.builder("dynamq.messages.sent.total")
                .description("Total number of messages sent to subscribers")
                .register(registry);
        messagesQos0Counter = Counter.builder("dynamq.messages.qos0")
                .description("Total messages received with QoS 0")
                .register(registry);
        messagesQos1Counter = Counter.builder("dynamq.messages.qos1")
                .description("Total messages received with QoS 1")
                .register(registry);
        messagesQos2Counter = Counter.builder("dynamq.messages.qos2")
                .description("Total messages received with QoS 2")
                .register(registry);
        kafkaPublishSuccessCounter = Counter.builder("dynamq.kafka.publish.success")
                .description("Total successful Kafka publishes")
                .register(registry);
        kafkaPublishFailedCounter = Counter.builder("dynamq.kafka.publish.failed")
                .description("Total failed Kafka publishes")
                .register(registry);
        Gauge.builder("dynamq.kafka.publish.backpressure.rejected", kafkaBackpressureRejected, AtomicLong::get)
                .description("Kafka publishes rejected due to producer write queue backpressure")
                .register(registry);
        messagesDroppedCounter = Counter.builder("dynamq.messages.dropped.total")
                .description("Total number of outbound MQTT messages dropped due to backpressure or full queues")
                .register(registry);
        backpressureDisconnectsCounter = Counter.builder("dynamq.connections.backpressure.disconnects")
                .description("Total number of clients disconnected due to sustained outbound backpressure")
                .register(registry);
        retainEvictionsCounter = Counter.builder("dynamq.retain.evictions.total")
                .description("Total number of retained messages evicted due to capacity, byte budget, or TTL")
                .register(registry);
        rejectedSubscriptionsCounter = Counter.builder("dynamq.subscriptions.rejected.total")
                .description("Total number of subscriptions rejected due to cap, ACL, or invalid filter")
                .register(registry);
        failoverConnectionsCleanedCounter = Counter.builder("dynamq.cluster.failover.connections.cleaned")
                .description("Total number of stale client connections cleaned up on cluster node failure")
                .register(registry);
        failoverLwtPublishedCounter = Counter.builder("dynamq.cluster.failover.lwt.published")
                .description("Total number of Last Will messages published during cluster node failover")
                .register(registry);
        kafkaCommandsReceivedCounter = Counter.builder("dynamq.kafka.commands.received")
                .description("Total number of commands received by KafkaCommandConsumer")
                .register(registry);
        kafkaCommandsFailedCounter = Counter.builder("dynamq.kafka.commands.failed")
                .description("Total number of commands that failed processing in KafkaCommandConsumer")
                .register(registry);

        // Latency histogram timers
        mqttPublishLatencyTimer = Timer.builder("dynamq.mqtt.publish.latency")
                .description("MQTT publish routing latency")
                .publishPercentileHistogram(true)
                .register(registry);
        kafkaPublishLatencyTimer = Timer.builder("dynamq.kafka.publish.latency")
                .description("Kafka publish latency")
                .publishPercentileHistogram(true)
                .register(registry);

        log.info("Metrics registered");
    }

    private static void calculateRates() {
        // Local rates (for this node only)
        long currentReceived = messagesReceived.get();
        long currentSent = messagesSent.get();
        receiveRate = (currentReceived - lastMessagesReceived.get()) / 5.0;
        sendRate = (currentSent - lastMessagesSent.get()) / 5.0;
        lastMessagesReceived.set(currentReceived);
        lastMessagesSent.set(currentSent);

        // Cluster-wide rates (from Redis)
        RedisAPI api = redis();
        if (api != null) {
            api.mget(List.of(
                    METRICS_KEY_PREFIX + "messagesReceived",
                    METRICS_KEY_PREFIX + "messagesSent")).onSuccess(response -> {
                        if (response != null && response.size() >= 2) {
                            long clusterReceived = parseRedisLong(response.get(0));
                            long clusterSent = parseRedisLong(response.get(1));
                            clusterReceiveRate = (clusterReceived - lastClusterReceived) / 5.0;
                            clusterSendRate = (clusterSent - lastClusterSent) / 5.0;
                            lastClusterReceived = clusterReceived;
                            lastClusterSent = clusterSent;
                        }
                    });
        }
    }

    private static long parseRedisLong(io.vertx.redis.client.Response response) {
        if (response == null)
            return 0;
        try {
            return Long.parseLong(response.toString());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /**
     * Register cluster start time in Redis using SETNX (only sets if not exists).
     * This ensures the earliest node's start time is preserved.
     */
    private void registerClusterStartTime() {
        RedisAPI api = redis();
        if (api == null)
            return;
        api.setnx(CLUSTER_START_TIME_KEY, String.valueOf(startTime))
                .onSuccess(result -> {
                    if (result.toInteger() == 1) {
                        log.info("Registered cluster start time: {}", startTime);
                    } else {
                        log.debug("Cluster start time already set by another node");
                    }
                })
                .onFailure(err -> log.warn("Failed to register cluster start time: {}", err.getMessage()));
    }

    private static final java.util.concurrent.ConcurrentHashMap<String, AtomicLong> pendingDeltas = new java.util.concurrent.ConcurrentHashMap<>();

    // Helper to increment and persist
    private static void incrementAndPersist(AtomicLong counter, String name) {
        counter.incrementAndGet();
        if (redis() != null) {
            pendingDeltas.computeIfAbsent(name, k -> new AtomicLong(0)).incrementAndGet();
        }
    }

    private static void addAndPersist(AtomicLong counter, String name, long delta) {
        counter.addAndGet(delta);
        if (redis() != null) {
            pendingDeltas.computeIfAbsent(name, k -> new AtomicLong(0)).addAndGet(delta);
        }
    }

    private static void flushMetrics() {
        RedisAPI api = redis();
        if (api == null)
            return;

        for (java.util.Map.Entry<String, AtomicLong> entry : pendingDeltas.entrySet()) {
            long delta = entry.getValue().getAndSet(0);
            if (delta != 0) {
                api.incrby(METRICS_KEY_PREFIX + entry.getKey(), String.valueOf(delta))
                        .onFailure(err -> log.warn("Failed to flush metric {} to Redis: {}", entry.getKey(),
                                err.getMessage()));
            }
        }
    }

    // Static methods for updating metrics (with Redis persistence)

    private static void incrementCounter(Counter counter) {
        if (counter != null) {
            counter.increment();
        }
    }

    public static void incrementActiveConnections() {
        activeConnections.incrementAndGet();
        incrementAndPersist(totalConnections, "totalConnections");
        incrementCounter(totalConnectionsCounter);
    }

    public static void decrementActiveConnections() {
        activeConnections.updateAndGet(v -> Math.max(0, v - 1));
    }

    public static void incrementRejectedConnections() {
        incrementAndPersist(rejectedConnections, "rejectedConnections");
        incrementCounter(rejectedConnectionsCounter);
    }

    public static void incrementMessagesReceived() {
        incrementAndPersist(messagesReceived, "messagesReceived");
        incrementCounter(messagesReceivedCounter);
    }

    public static void incrementMessagesReceived(int qos) {
        incrementAndPersist(messagesReceived, "messagesReceived");
        incrementCounter(messagesReceivedCounter);
        switch (qos) {
            case 0:
                incrementAndPersist(messagesQos0, "messagesQos0");
                incrementCounter(messagesQos0Counter);
                break;
            case 1:
                incrementAndPersist(messagesQos1, "messagesQos1");
                incrementCounter(messagesQos1Counter);
                break;
            case 2:
                incrementAndPersist(messagesQos2, "messagesQos2");
                incrementCounter(messagesQos2Counter);
                break;
        }
    }

    public static void incrementMessagesSent() {
        incrementAndPersist(messagesSent, "messagesSent");
        incrementCounter(messagesSentCounter);
    }

    public static void incrementKafkaSuccess() {
        incrementAndPersist(kafkaPublishSuccess, "kafkaPublishSuccess");
        incrementCounter(kafkaPublishSuccessCounter);
    }

    public static void incrementKafkaFailed() {
        incrementAndPersist(kafkaPublishFailed, "kafkaPublishFailed");
        incrementCounter(kafkaPublishFailedCounter);
    }

    public static void incrementKafkaBackpressureRejected() {
        incrementAndPersist(kafkaBackpressureRejected, "kafkaBackpressureRejected");
    }

    public static void incrementMessagesDropped() {
        incrementAndPersist(messagesDropped, "messagesDropped");
        incrementCounter(messagesDroppedCounter);
    }

    public static void incrementBackpressureDisconnects() {
        incrementAndPersist(backpressureDisconnects, "backpressureDisconnects");
        incrementCounter(backpressureDisconnectsCounter);
    }

    public static void incrementRetainEvictions() {
        incrementAndPersist(retainEvictions, "retainEvictions");
        incrementCounter(retainEvictionsCounter);
    }

    public static void incrementRejectedSubscriptions() {
        incrementAndPersist(rejectedSubscriptions, "rejectedSubscriptions");
        incrementCounter(rejectedSubscriptionsCounter);
    }

    public static void incrementFailoverConnectionsCleaned() {
        incrementAndPersist(failoverConnectionsCleaned, "failoverConnectionsCleaned");
        incrementCounter(failoverConnectionsCleanedCounter);
    }

    public static void incrementFailoverLwtPublished() {
        incrementAndPersist(failoverLwtPublished, "failoverLwtPublished");
        incrementCounter(failoverLwtPublishedCounter);
    }

    public static void incrementKafkaCommandsReceived() {
        incrementAndPersist(kafkaCommandsReceived, "kafkaCommandsReceived");
        incrementCounter(kafkaCommandsReceivedCounter);
    }

    public static void incrementKafkaCommandsFailed() {
        incrementAndPersist(kafkaCommandsFailed, "kafkaCommandsFailed");
        incrementCounter(kafkaCommandsFailedCounter);
    }

    public static void incrementSubscriptions(int count) {
        if (count <= 0) {
            return;
        }
        addAndPersist(subscriptionCount, "subscriptionCount", count);
    }

    public static void decrementSubscriptions(int count) {
        if (count <= 0) {
            return;
        }
        subscriptionCount.updateAndGet(v -> Math.max(0, v - count));
        if (redis() != null) {
            pendingDeltas.computeIfAbsent("subscriptionCount", k -> new AtomicLong(0)).addAndGet(-count);
        }
    }

    public static void recordPublishLatency(long durationNanos) {
        Timer timer = mqttPublishLatencyTimer;
        if (timer != null && durationNanos >= 0) {
            timer.record(durationNanos, TimeUnit.NANOSECONDS);
        }
    }

    public static void recordKafkaPublishLatency(long durationNanos) {
        Timer timer = kafkaPublishLatencyTimer;
        if (timer != null && durationNanos >= 0) {
            timer.record(durationNanos, TimeUnit.NANOSECONDS);
        }
    }

    /**
     * Reset in-memory metric counters/gauges (intended for unit tests).
     */
    public static void resetInMemoryMetrics() {
        activeConnections.set(0);
        totalConnections.set(0);
        rejectedConnections.set(0);
        messagesReceived.set(0);
        messagesSent.set(0);
        subscriptionCount.set(0);
        messagesQos0.set(0);
        messagesQos1.set(0);
        messagesQos2.set(0);
        kafkaPublishSuccess.set(0);
        kafkaPublishFailed.set(0);
        kafkaBackpressureRejected.set(0);
        messagesDropped.set(0);
        backpressureDisconnects.set(0);
        retainEvictions.set(0);
        rejectedSubscriptions.set(0);
        failoverConnectionsCleaned.set(0);
        failoverLwtPublished.set(0);
        kafkaCommandsReceived.set(0);
        kafkaCommandsFailed.set(0);
        pendingDeltas.clear();
    }

    // Getters for API
    public static long getActiveConnections() {
        return activeConnections.get();
    }

    public static long getTotalConnections() {
        return totalConnections.get();
    }

    public static long getRejectedConnections() {
        return rejectedConnections.get();
    }

    public static long getMessagesReceived() {
        return messagesReceived.get();
    }

    public static long getMessagesSent() {
        return messagesSent.get();
    }

    public static long getSubscriptionCount() {
        return subscriptionCount.get();
    }

    public static long getMessagesQos0() {
        return messagesQos0.get();
    }

    public static long getMessagesQos1() {
        return messagesQos1.get();
    }

    public static long getMessagesQos2() {
        return messagesQos2.get();
    }

    public static long getKafkaPublishSuccess() {
        return kafkaPublishSuccess.get();
    }

    public static long getKafkaPublishFailed() {
        return kafkaPublishFailed.get();
    }

    public static long getKafkaBackpressureRejected() {
        return kafkaBackpressureRejected.get();
    }

    public static long getMessagesDropped() {
        return messagesDropped.get();
    }

    public static long getBackpressureDisconnects() {
        return backpressureDisconnects.get();
    }

    public static long getRetainEvictions() {
        return retainEvictions.get();
    }

    public static long getRejectedSubscriptions() {
        return rejectedSubscriptions.get();
    }

    public static long getFailoverConnectionsCleaned() {
        return failoverConnectionsCleaned.get();
    }

    public static long getFailoverLwtPublished() {
        return failoverLwtPublished.get();
    }

    public static long getKafkaCommandsReceived() {
        return kafkaCommandsReceived.get();
    }

    public static long getKafkaCommandsFailed() {
        return kafkaCommandsFailed.get();
    }

    public static double getReceiveRate() {
        return receiveRate;
    }

    public static double getSendRate() {
        return sendRate;
    }

    // Cluster-wide rate getters
    public static double getClusterReceiveRate() {
        return clusterReceiveRate;
    }

    public static double getClusterSendRate() {
        return clusterSendRate;
    }

    public static String getClusterStartTimeKey() {
        return CLUSTER_START_TIME_KEY;
    }

    public static long getUptimeSeconds() {
        return (System.currentTimeMillis() - startTime) / 1000;
    }
}
