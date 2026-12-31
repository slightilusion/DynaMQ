package org.dynabot.health;

import com.hazelcast.cluster.ClusterState;
import com.hazelcast.core.Hazelcast;
import com.hazelcast.core.HazelcastInstance;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.core.net.NetClient;
import io.vertx.core.net.NetClientOptions;
import io.vertx.redis.client.Redis;
import io.vertx.redis.client.RedisAPI;
import io.vertx.redis.client.RedisOptions;
import lombok.extern.slf4j.Slf4j;
import org.dynabot.config.AppConfig;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * Shared non-blocking dependency health probe service.
 * Checks Redis (PING), Kafka broker reachability (non-blocking TCP connect),
 * and Hazelcast cluster state when enabled, with bounded timeouts and short-TTL caching.
 */
@Slf4j
public class HealthProbeService {

    public static final long DEFAULT_PROBE_TIMEOUT_MS = 2000L;
    public static final long DEFAULT_CACHE_TTL_MS = 3000L;

    private static final ConcurrentHashMap<Vertx, HealthProbeService> SHARED_INSTANCES = new ConcurrentHashMap<>();

    private final Vertx vertx;
    private final AppConfig config;
    private final long probeTimeoutMs;
    private final long cacheTtlMs;

    private final Supplier<Future<ComponentHealth>> redisProbe;
    private final Supplier<Future<ComponentHealth>> kafkaProbe;
    private final Supplier<Future<ComponentHealth>> hazelcastProbe;

    private volatile Redis redisClient;
    private volatile RedisAPI redisApi;
    private volatile NetClient netClient;

    // Short-TTL cache + in-flight coalescing
    private volatile HealthReport cachedReport;
    private volatile long cachedAtMs;
    private Future<HealthReport> inFlightHealthCheck;
    private final AtomicBoolean draining = new AtomicBoolean(false);

    public static HealthProbeService getShared(Vertx vertx, AppConfig config) {
        return SHARED_INSTANCES.computeIfAbsent(vertx, v -> new HealthProbeService(v, config));
    }

    public static void markSharedDraining(Vertx vertx) {
        if (vertx == null) {
            return;
        }
        HealthProbeService existing = SHARED_INSTANCES.get(vertx);
        if (existing != null) {
            existing.markDraining();
        }
    }

    public static void clearShared(Vertx vertx) {
        HealthProbeService removed = SHARED_INSTANCES.remove(vertx);
        if (removed != null) {
            removed.close();
        }
    }

    public HealthProbeService(Vertx vertx, AppConfig config) {
        this(vertx, config, DEFAULT_PROBE_TIMEOUT_MS, DEFAULT_CACHE_TTL_MS);
    }

    public HealthProbeService(Vertx vertx, AppConfig config, long probeTimeoutMs, long cacheTtlMs) {
        this.vertx = vertx;
        this.config = config;
        this.probeTimeoutMs = probeTimeoutMs;
        this.cacheTtlMs = cacheTtlMs;
        this.redisProbe = this::probeRedisDefault;
        this.kafkaProbe = this::probeKafkaDefault;
        this.hazelcastProbe = this::probeHazelcastDefault;
    }

    /**
     * Constructor with injectable probes for deterministic testing.
     */
    public HealthProbeService(
            Vertx vertx,
            AppConfig config,
            long probeTimeoutMs,
            long cacheTtlMs,
            Supplier<Future<ComponentHealth>> redisProbe,
            Supplier<Future<ComponentHealth>> kafkaProbe,
            Supplier<Future<ComponentHealth>> hazelcastProbe) {
        this.vertx = vertx;
        this.config = config;
        this.probeTimeoutMs = probeTimeoutMs;
        this.cacheTtlMs = cacheTtlMs;
        this.redisProbe = redisProbe != null ? redisProbe : this::probeRedisDefault;
        this.kafkaProbe = kafkaProbe != null ? kafkaProbe : this::probeKafkaDefault;
        this.hazelcastProbe = hazelcastProbe != null ? hazelcastProbe : this::probeHazelcastDefault;
    }

    /**
     * Mark this broker instance as draining for shutdown.
     * Immediately flips readiness checks to unhealthy (HTTP 503) and bypasses any cached healthy report.
     */
    public void markDraining() {
        if (draining.compareAndSet(false, true)) {
            log.info("HealthProbeService marked as draining; readiness probes will return 503");
        }
        invalidateCache();
    }

    /**
     * Returns true if the broker has entered shutdown draining state.
     */
    public boolean isDraining() {
        return draining.get();
    }

    /**
     * Run or return cached health check across all dependencies.
     */
    public Future<HealthReport> checkHealth() {
        if (draining.get()) {
            return Future.succeededFuture(buildDrainingReport());
        }

        long now = System.currentTimeMillis();
        HealthReport current = cachedReport;
        if (current != null && (now - cachedAtMs) < cacheTtlMs) {
            return Future.succeededFuture(current);
        }

        synchronized (this) {
            if (draining.get()) {
                return Future.succeededFuture(buildDrainingReport());
            }
            now = System.currentTimeMillis();
            if (cachedReport != null && (now - cachedAtMs) < cacheTtlMs) {
                return Future.succeededFuture(cachedReport);
            }
            if (inFlightHealthCheck != null) {
                return inFlightHealthCheck;
            }

            Future<ComponentHealth> redisFuture = config.isRedisEnabled()
                    ? withTimeout(redisProbe.get(), "redis")
                    : Future.succeededFuture(ComponentHealth.disabled("redis"));

            Future<ComponentHealth> kafkaFuture = config.isKafkaEnabled()
                    ? withTimeout(kafkaProbe.get(), "kafka")
                    : Future.succeededFuture(ComponentHealth.disabled("kafka"));

            Future<ComponentHealth> hazelcastFuture = config.isClusterEnabled()
                    ? withTimeout(hazelcastProbe.get(), "hazelcast")
                    : Future.succeededFuture(ComponentHealth.disabled("hazelcast"));

            Future<HealthReport> combined = Future.all(redisFuture, kafkaFuture, hazelcastFuture)
                    .map(cf -> {
                        if (draining.get()) {
                            return buildDrainingReport();
                        }
                        ComponentHealth redis = redisFuture.result();
                        ComponentHealth kafka = kafkaFuture.result();
                        ComponentHealth hazelcast = hazelcastFuture.result();
                        boolean healthy = redis.isHealthy() && kafka.isHealthy() && hazelcast.isHealthy();
                        return new HealthReport(healthy, Instant.now().toString(), redis, kafka, hazelcast);
                    })
                    .onComplete(ar -> {
                        synchronized (HealthProbeService.this) {
                            if (ar.succeeded() && !draining.get()) {
                                cachedReport = ar.result();
                                cachedAtMs = System.currentTimeMillis();
                            }
                            inFlightHealthCheck = null;
                        }
                    });

            if (!combined.isComplete()) {
                inFlightHealthCheck = combined;
            }
            return combined;
        }
    }

    private HealthReport buildDrainingReport() {
        ComponentHealth redis = config != null && config.isRedisEnabled()
                ? ComponentHealth.down("redis", "Broker is draining")
                : ComponentHealth.disabled("redis");
        ComponentHealth kafka = config != null && config.isKafkaEnabled()
                ? ComponentHealth.down("kafka", "Broker is draining")
                : ComponentHealth.disabled("kafka");
        ComponentHealth hazelcast = config != null && config.isClusterEnabled()
                ? ComponentHealth.down("hazelcast", "Broker is draining")
                : ComponentHealth.disabled("hazelcast");
        return new HealthReport(false, true, Instant.now().toString(), redis, kafka, hazelcast);
    }

    /**
     * Convenience method returning Kafka component health (using the shared cached health report).
     */
    public Future<ComponentHealth> checkKafka() {
        return checkHealth().map(HealthReport::getKafka);
    }

    /**
     * Invalidate cached health report.
     */
    public void invalidateCache() {
        synchronized (this) {
            cachedReport = null;
            cachedAtMs = 0L;
        }
    }

    private Future<ComponentHealth> withTimeout(Future<ComponentHealth> probeFuture, String componentName) {
        Promise<ComponentHealth> promise = Promise.promise();
        long timerId = vertx.setTimer(probeTimeoutMs, id -> {
            if (promise.tryComplete(ComponentHealth.down(componentName, "Health probe timed out after " + probeTimeoutMs + "ms"))) {
                log.warn("Health probe for {} timed out after {}ms", componentName, probeTimeoutMs);
            }
        });

        probeFuture.onComplete(ar -> {
            vertx.cancelTimer(timerId);
            if (ar.succeeded() && ar.result() != null) {
                promise.tryComplete(ar.result());
            } else {
                String msg = ar.cause() != null ? ar.cause().getMessage() : "Unknown error";
                promise.tryComplete(ComponentHealth.down(componentName, msg));
            }
        });

        return promise.future();
    }

    private Future<ComponentHealth> probeRedisDefault() {
        try {
            RedisAPI api = getOrCreateRedisApi();
            return api.ping(List.of())
                    .map(resp -> ComponentHealth.up("redis"))
                    .recover(err -> Future.succeededFuture(ComponentHealth.down("redis", err.getMessage())));
        } catch (Exception e) {
            return Future.succeededFuture(ComponentHealth.down("redis", e.getMessage()));
        }
    }

    private RedisAPI getOrCreateRedisApi() {
        if (redisApi == null) {
            synchronized (this) {
                if (redisApi == null) {
                    RedisOptions options = new RedisOptions()
                            .setConnectionString(config.getRedisConnectionString());
                    redisClient = Redis.createClient(vertx, options);
                    redisApi = RedisAPI.api(redisClient);
                }
            }
        }
        return redisApi;
    }

    private Future<ComponentHealth> probeKafkaDefault() {
        String bootstrapServers = config.getKafkaBootstrapServers();
        if (bootstrapServers == null || bootstrapServers.isBlank()) {
            return Future.succeededFuture(ComponentHealth.down("kafka", "No Kafka bootstrap servers configured"));
        }

        List<HostPort> targets = parseBootstrapServers(bootstrapServers);
        if (targets.isEmpty()) {
            return Future.succeededFuture(ComponentHealth.down("kafka", "Invalid Kafka bootstrap servers: " + bootstrapServers));
        }

        NetClient client = getOrCreateNetClient();
        return tryConnectKafkaTargets(client, targets, 0, null);
    }

    private Future<ComponentHealth> tryConnectKafkaTargets(NetClient client, List<HostPort> targets, int index, String lastError) {
        if (index >= targets.size()) {
            return Future.succeededFuture(ComponentHealth.down("kafka",
                    lastError != null ? lastError : "Unable to reach Kafka brokers"));
        }

        HostPort target = targets.get(index);
        return client.connect(target.port, target.host)
                .compose(socket -> {
                    socket.close();
                    return Future.succeededFuture(ComponentHealth.up("kafka"));
                })
                .recover(err -> tryConnectKafkaTargets(client, targets, index + 1, err.getMessage()));
    }

    private NetClient getOrCreateNetClient() {
        if (netClient == null) {
            synchronized (this) {
                if (netClient == null) {
                    NetClientOptions options = new NetClientOptions()
                            .setConnectTimeout((int) Math.min(probeTimeoutMs, Integer.MAX_VALUE));
                    netClient = vertx.createNetClient(options);
                }
            }
        }
        return netClient;
    }

    private Future<ComponentHealth> probeHazelcastDefault() {
        try {
            Set<HazelcastInstance> instances = Hazelcast.getAllHazelcastInstances();
            if (instances == null || instances.isEmpty()) {
                return Future.succeededFuture(ComponentHealth.down("hazelcast", "No active Hazelcast instance"));
            }

            for (HazelcastInstance instance : instances) {
                if (instance.getLifecycleService().isRunning()) {
                    ClusterState state = instance.getCluster().getClusterState();
                    int memberCount = instance.getCluster().getMembers().size();
                    if (state != ClusterState.PASSIVE && memberCount > 0) {
                        JsonObject details = new JsonObject()
                                .put("members", memberCount)
                                .put("clusterState", state.name());
                        return Future.succeededFuture(ComponentHealth.up("hazelcast", details));
                    }
                }
            }

            return Future.succeededFuture(ComponentHealth.down("hazelcast", "Hazelcast cluster is not active"));
        } catch (Exception e) {
            return Future.succeededFuture(ComponentHealth.down("hazelcast", e.getMessage()));
        }
    }

    static List<HostPort> parseBootstrapServers(String bootstrapServers) {
        List<HostPort> result = new ArrayList<>();
        if (bootstrapServers == null) {
            return result;
        }
        for (String raw : bootstrapServers.split(",")) {
            String trimmed = raw.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            int colonIdx = trimmed.lastIndexOf(':');
            if (colonIdx > 0 && colonIdx < trimmed.length() - 1) {
                String host = trimmed.substring(0, colonIdx).trim();
                try {
                    int port = Integer.parseInt(trimmed.substring(colonIdx + 1).trim());
                    if (!host.isEmpty() && port > 0 && port <= 65535) {
                        result.add(new HostPort(host, port));
                    }
                } catch (NumberFormatException ignored) {
                    // skip invalid port
                }
            } else {
                result.add(new HostPort(trimmed, 9092));
            }
        }
        return result;
    }

    public void close() {
        if (netClient != null) {
            netClient.close();
            netClient = null;
        }
        if (redisClient != null) {
            redisClient.close();
            redisClient = null;
            redisApi = null;
        }
    }

    record HostPort(String host, int port) {
    }

    public static class ComponentHealth {
        private final String name;
        private final String status;
        private final boolean enabled;
        private final boolean healthy;
        private final String error;
        private final JsonObject extraDetails;

        private ComponentHealth(String name, String status, boolean enabled, boolean healthy, String error, JsonObject extraDetails) {
            this.name = name;
            this.status = status;
            this.enabled = enabled;
            this.healthy = healthy;
            this.error = error;
            this.extraDetails = extraDetails;
        }

        public static ComponentHealth up(String name) {
            return new ComponentHealth(name, "UP", true, true, null, null);
        }

        public static ComponentHealth up(String name, JsonObject extraDetails) {
            return new ComponentHealth(name, "UP", true, true, null, extraDetails);
        }

        public static ComponentHealth down(String name, String error) {
            return new ComponentHealth(name, "DOWN", true, false, error, null);
        }

        public static ComponentHealth disabled(String name) {
            return new ComponentHealth(name, "DISABLED", false, true, null, null);
        }

        public String getName() {
            return name;
        }

        public String getStatus() {
            return status;
        }

        public boolean isEnabled() {
            return enabled;
        }

        public boolean isHealthy() {
            return healthy;
        }

        public String getError() {
            return error;
        }

        public JsonObject toJson() {
            JsonObject json = new JsonObject()
                    .put("status", status)
                    .put("enabled", enabled);
            if (error != null && !error.isBlank()) {
                json.put("error", error);
            }
            if (extraDetails != null) {
                json.mergeIn(extraDetails);
            }
            return json;
        }
    }

    public static class HealthReport {
        private final boolean healthy;
        private final boolean draining;
        private final String timestamp;
        private final ComponentHealth redis;
        private final ComponentHealth kafka;
        private final ComponentHealth hazelcast;

        public HealthReport(boolean healthy, String timestamp, ComponentHealth redis,
                            ComponentHealth kafka, ComponentHealth hazelcast) {
            this(healthy, false, timestamp, redis, kafka, hazelcast);
        }

        public HealthReport(boolean healthy, boolean draining, String timestamp, ComponentHealth redis,
                            ComponentHealth kafka, ComponentHealth hazelcast) {
            this.healthy = healthy;
            this.draining = draining;
            this.timestamp = timestamp;
            this.redis = redis;
            this.kafka = kafka;
            this.hazelcast = hazelcast;
        }

        public boolean isHealthy() {
            return healthy;
        }

        public boolean isDraining() {
            return draining;
        }

        public String getTimestamp() {
            return timestamp;
        }

        public ComponentHealth getRedis() {
            return redis;
        }

        public ComponentHealth getKafka() {
            return kafka;
        }

        public ComponentHealth getHazelcast() {
            return hazelcast;
        }

        public JsonObject toJson(String healthyStatusLabel, String kafkaBootstrapServers) {
            JsonObject kafkaJson = kafka.toJson();
            if (kafkaBootstrapServers != null) {
                kafkaJson.put("bootstrapServers", kafkaBootstrapServers);
            }

            JsonObject components = new JsonObject()
                    .put("redis", redis.toJson())
                    .put("kafka", kafkaJson)
                    .put("hazelcast", hazelcast.toJson());

            String statusLabel = draining ? "DRAINING" : (healthy ? healthyStatusLabel : "DOWN");
            JsonObject json = new JsonObject()
                    .put("status", statusLabel)
                    .put("timestamp", timestamp)
                    .put("components", components);
            if (draining) {
                json.put("draining", true);
            }
            return json;
        }
    }
}
