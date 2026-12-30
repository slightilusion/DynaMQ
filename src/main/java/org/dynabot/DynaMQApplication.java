package org.dynabot;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.jvm.ClassLoaderMetrics;
import io.micrometer.core.instrument.binder.jvm.JvmGcMetrics;
import io.micrometer.core.instrument.binder.jvm.JvmMemoryMetrics;
import io.micrometer.core.instrument.binder.jvm.JvmThreadMetrics;
import io.micrometer.core.instrument.binder.system.ProcessorMetrics;
import io.micrometer.prometheus.PrometheusConfig;
import io.micrometer.prometheus.PrometheusMeterRegistry;
import org.slf4j.MDC;
import io.vertx.config.ConfigRetriever;
import io.vertx.config.ConfigRetrieverOptions;
import io.vertx.config.ConfigStoreOptions;
import io.vertx.core.*;
import io.vertx.core.json.JsonObject;
import io.vertx.micrometer.MicrometerMetricsOptions;
import io.vertx.micrometer.VertxPrometheusOptions;
import lombok.extern.slf4j.Slf4j;
import org.dynabot.admin.AdminApiVerticle;
import org.dynabot.cluster.ClusterMessageRouter;
import org.dynabot.cluster.NodeHealthMonitor;
import org.dynabot.config.AppConfig;
import org.dynabot.metrics.MetricsVerticle;
import org.dynabot.mqtt.MqttBrokerVerticle;
import org.dynabot.session.RedisSessionManager;
import org.dynabot.session.SessionManager;
import org.dynabot.subscription.SubscriptionManager;

/**
 * DynaMQ Application Entry Point.
 * High-performance MQTT Broker based on Vert.x for million-scale IoT devices.
 */
@Slf4j
public class DynaMQApplication {

    private static Vertx vertx;
    private static AppConfig appConfig;
    private static NodeHealthMonitor nodeHealthMonitor;
    private static SessionManager sharedSessionManager;
    private static SubscriptionManager sharedSubscriptionManager;
    private static ClusterMessageRouter sharedClusterRouter;

    public static void main(String[] args) {
        log.info("Starting DynaMQ MQTT Broker...");

        // Load configuration first with a temporary Vertx instance
        Vertx tempVertx = Vertx.vertx();
        loadConfiguration(tempVertx)
                .onSuccess(config -> {
                    tempVertx.close();
                    try {
                        appConfig = new AppConfig(config);
                    } catch (IllegalStateException e) {
                        log.error("Invalid security configuration: {}", e.getMessage());
                        System.exit(1);
                        return;
                    }
                    MDC.put("nodeId", appConfig.getNodeName());
                    startApplication();
                    registerShutdownHook();
                })
                .onFailure(err -> {
                    log.error("Failed to load configuration", err);
                    tempVertx.close();
                    System.exit(1);
                });
    }

    /**
     * Register JVM shutdown hook for graceful shutdown
     */
    private static void registerShutdownHook() {
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            if (vertx != null) {
                log.info("Shutdown hook triggered - initiating graceful shutdown...");

                try {
                    // Give time for pending operations to complete
                    long shutdownTimeout = 10000; // 10 seconds

                    // Stop NodeHealthMonitor first
                    if (nodeHealthMonitor != null) {
                        nodeHealthMonitor.stop();
                    }

                    // Stop node-shared cluster router and kick subscriber
                    if (sharedClusterRouter != null) {
                        sharedClusterRouter.stop();
                    }
                    if (sharedSessionManager instanceof RedisSessionManager) {
                        ((RedisSessionManager) sharedSessionManager).stop();
                    }

                    vertx.close()
                            .toCompletionStage()
                            .toCompletableFuture()
                            .get(shutdownTimeout, java.util.concurrent.TimeUnit.MILLISECONDS);

                    log.info("Graceful shutdown completed successfully");
                } catch (Exception e) {
                    log.error("Error during graceful shutdown: {}", e.getMessage());
                }
            }
        }, "DynaMQ-Shutdown-Hook"));

        log.info("Shutdown hook registered for graceful shutdown");
    }

    private static Future<JsonObject> loadConfiguration(Vertx vertx) {
        ConfigStoreOptions yamlStore = new ConfigStoreOptions()
                .setType("file")
                .setFormat("yaml")
                .setConfig(new JsonObject().put("path", "application.yml"));

        ConfigRetrieverOptions options = new ConfigRetrieverOptions()
                .addStore(yamlStore);

        ConfigRetriever retriever = ConfigRetriever.create(vertx, options);
        return retriever.getConfig();
    }

    private static void startApplication() {
        // Configure Vert.x options with metrics
        VertxOptions vertxOptions = new VertxOptions();

        if (appConfig.isMetricsEnabled()) {
            PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
            registerJvmMetrics(registry);
            vertxOptions.setMetricsOptions(new MicrometerMetricsOptions()
                    .setPrometheusOptions(new VertxPrometheusOptions().setEnabled(true))
                    .setMicrometerRegistry(registry)
                    .setEnabled(true));
        }

        // Create Vertx instance
        if (appConfig.isClusterEnabled()) {
            startClusteredVertx(vertxOptions);
        } else {
            vertx = Vertx.vertx(vertxOptions);
            deployVerticles();
        }
    }

    private static void startClusteredVertx(VertxOptions options) {
        log.info("Starting in clustered mode...");
        Vertx.clusteredVertx(options)
                .onSuccess(v -> {
                    vertx = v;
                    log.info("Clustered Vertx started successfully");
                    deployVerticles();
                })
                .onFailure(err -> {
                    log.error("Failed to start clustered Vertx", err);
                    System.exit(1);
                });
    }

    private static void deployVerticles() {
        // Create node-shared routing state once per JVM
        initializeSharedManagers();

        // Deploy Metrics Verticle first if enabled
        Future<String> metricsFuture = appConfig.isMetricsEnabled()
                ? deployMetricsVerticle()
                : Future.succeededFuture();

        // Chain deployments: Metrics -> MQTT Broker -> Admin API
        metricsFuture
                .compose(v -> deployMqttBrokerVerticles())
                .compose(v -> deployAdminApiVerticle())
                .onSuccess(v -> {
                    // Start NodeHealthMonitor for cluster node registration (reusing shared SessionManager)
                    if (appConfig.isClusterEnabled() && appConfig.isRedisEnabled()) {
                        nodeHealthMonitor = new NodeHealthMonitor(vertx, appConfig, sharedSessionManager);
                        nodeHealthMonitor.start();
                        log.info("NodeHealthMonitor started for cluster node registration");
                    }
                    logStartupComplete();
                })
                .onFailure(DynaMQApplication::handleDeploymentFailure);
    }

    private static void initializeSharedManagers() {
        sharedSessionManager = SessionManager.create(vertx, appConfig);
        if (sharedSessionManager instanceof RedisSessionManager) {
            ((RedisSessionManager) sharedSessionManager).subscribeToKickCommands();
        }

        sharedSubscriptionManager = createSharedSubscriptionManager(vertx, appConfig);
        sharedClusterRouter = new ClusterMessageRouter(
                vertx, sharedSessionManager, sharedSubscriptionManager, appConfig);

        log.info("Initialized node-shared SessionManager, SubscriptionManager, and ClusterMessageRouter");
    }

    public static SubscriptionManager createSharedSubscriptionManager(Vertx vertx, AppConfig config) {
        SubscriptionManager subscriptionManager = SubscriptionManager.create(vertx);
        if (config.isRedisEnabled()) {
            try {
                io.vertx.redis.client.RedisOptions options = new io.vertx.redis.client.RedisOptions()
                        .setConnectionString(config.getRedisConnectionString());
                io.vertx.redis.client.Redis.createClient(vertx, options)
                        .connect()
                        .onSuccess(conn -> {
                            subscriptionManager.setRedis(io.vertx.redis.client.RedisAPI.api(conn));
                            log.info("Shared SubscriptionManager connected to Redis for persistence");
                        })
                        .onFailure(err -> log.warn("Failed to connect shared SubscriptionManager to Redis: {}",
                                err.getMessage()));
            } catch (Exception e) {
                log.warn("Failed to setup Redis for shared SubscriptionManager: {}", e.getMessage());
            }
        }
        return subscriptionManager;
    }

    private static Future<String> deployMetricsVerticle() {
        log.info("Deploying MetricsVerticle...");
        DeploymentOptions options = new DeploymentOptions()
                .setConfig(appConfig.getConfig());
        return vertx.deployVerticle(new MetricsVerticle(), options);
    }

    private static Future<String> deployMqttBrokerVerticles() {
        log.info("Deploying {} MqttBrokerVerticle instances with shared node routing state...",
                appConfig.getVerticleInstances());

        DeploymentOptions options = new DeploymentOptions()
                .setInstances(appConfig.getVerticleInstances())
                .setConfig(appConfig.getConfig());

        return vertx.deployVerticle(
                () -> new MqttBrokerVerticle(sharedSessionManager, sharedSubscriptionManager, sharedClusterRouter),
                options);
    }

    private static Future<String> deployAdminApiVerticle() {
        log.info("Deploying AdminApiVerticle...");
        DeploymentOptions options = new DeploymentOptions()
                .setConfig(appConfig.getConfig());
        return vertx.deployVerticle(new AdminApiVerticle(), options);
    }

    private static void logStartupComplete() {
        int adminPort = appConfig.getConfig().getInteger("admin.port", 8080);
        log.info("==================================================");
        log.info("  DynaMQ MQTT Broker Started Successfully!");
        log.info("==================================================");
        log.info("  MQTT Port:      {}", appConfig.getServerPort());
        log.info("  Admin API:      http://localhost:{}", adminPort);
        log.info("  Verticles:      {}", appConfig.getVerticleInstances());
        log.info("  Cluster:        {}", appConfig.isClusterEnabled() ? "enabled" : "disabled");
        log.info("  Redis:          {}", appConfig.isRedisEnabled() ? "enabled" : "disabled");
        log.info("  Kafka:          {}", appConfig.isKafkaEnabled() ? "enabled" : "disabled");
        log.info("  Metrics:        http://localhost:{}{}", appConfig.getMetricsPort(), appConfig.getMetricsPath());
        log.info("==================================================");
    }

    private static void handleDeploymentFailure(Throwable err) {
        log.error("Failed to deploy verticles", err);
        if (vertx != null) {
            vertx.close();
        }
        System.exit(1);
    }

    /**
     * Register Micrometer JVM and system metric binders on the given registry.
     */
    public static void registerJvmMetrics(MeterRegistry registry) {
        new JvmMemoryMetrics().bindTo(registry);
        new JvmGcMetrics().bindTo(registry);
        new JvmThreadMetrics().bindTo(registry);
        new ClassLoaderMetrics().bindTo(registry);
        new ProcessorMetrics().bindTo(registry);
    }

    /**
     * Get the shared AppConfig instance
     */
    public static AppConfig getAppConfig() {
        return appConfig;
    }

    /**
     * Get the Vertx instance
     */
    public static Vertx getVertx() {
        return vertx;
    }
}
