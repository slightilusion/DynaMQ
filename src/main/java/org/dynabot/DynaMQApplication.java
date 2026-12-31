package org.dynabot;

import com.hazelcast.config.Config;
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
import io.vertx.spi.cluster.hazelcast.HazelcastClusterManager;
import lombok.extern.slf4j.Slf4j;
import org.dynabot.acl.AclProvider;
import org.dynabot.acl.RedisAclProvider;
import org.dynabot.admin.AdminApiVerticle;
import org.dynabot.cluster.ClusterConfigLoader;
import org.dynabot.cluster.ClusterMessageRouter;
import org.dynabot.cluster.NodeHealthMonitor;
import org.dynabot.config.AppConfig;
import org.dynabot.health.HealthProbeService;
import org.dynabot.kafka.KafkaCommandConsumer;
import org.dynabot.metrics.MetricsVerticle;
import org.dynabot.mqtt.MqttBrokerVerticle;
import org.dynabot.mqtt.delivery.OutboundMessageDelivery;
import org.dynabot.mqtt.handler.PublishHandler;
import org.dynabot.retain.RedisRetainMessageStore;
import org.dynabot.retain.RetainMessageStore;
import org.dynabot.session.OfflineMessageStore;
import org.dynabot.session.RedisSessionManager;
import org.dynabot.session.ResilientRedisClient;
import org.dynabot.session.SessionManager;
import org.dynabot.subscription.SubscriptionManager;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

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
    private static RetainMessageStore sharedRetainMessageStore;
    private static AclProvider sharedAclProvider;
    private static OfflineMessageStore sharedOfflineMessageStore;
    private static PublishHandler failoverPublishHandler;
    private static KafkaCommandConsumer kafkaCommandConsumer;
    private static String metricsDeploymentId;
    private static String mqttDeploymentId;
    private static String adminDeploymentId;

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
                    long shutdownTimeout = resolveShutdownTimeoutMs(appConfig);
                    if (shutdownTimeout > 0) {
                        shutdownAsync()
                                .toCompletionStage()
                                .toCompletableFuture()
                                .get(shutdownTimeout, TimeUnit.MILLISECONDS);
                    } else {
                        shutdownAsync()
                                .toCompletionStage()
                                .toCompletableFuture()
                                .get();
                    }

                    log.info("Graceful shutdown completed successfully");
                } catch (Exception e) {
                    log.error("Error during graceful shutdown: {}", e.getMessage());
                }
            }
        }, "DynaMQ-Shutdown-Hook"));

        log.info("Shutdown hook registered for graceful shutdown (timeout={}ms)", resolveShutdownTimeoutMs(appConfig));
    }

    static long resolveShutdownTimeoutMs(AppConfig config) {
        return config != null ? config.getShutdownTimeoutMs() : AppConfig.DEFAULT_SHUTDOWN_TIMEOUT_MS;
    }

    /**
     * Perform ordered asynchronous graceful shutdown:
     * 1. Mark HealthProbeService as draining so /ready immediately returns HTTP 503
     * 2. Wait readiness-drain-delay-ms before undeploying verticles
     * 3. Stop node-level KafkaCommandConsumer
     * 4. Undeploy verticles (admin, MQTT broker drain + listener/endpoint close + Kafka flush, metrics)
     * 5. Stop NodeHealthMonitor (await Redis unregistration) and shared cluster/session/retain/ACL managers
     * 6. Close shared HealthProbeService and ResilientRedisClient
     * 7. Close Vert.x instance
     */
    public static Future<Void> shutdownAsync() {
        List<String> deploymentIds = new ArrayList<>();
        if (adminDeploymentId != null) {
            deploymentIds.add(adminDeploymentId);
        }
        if (mqttDeploymentId != null) {
            deploymentIds.add(mqttDeploymentId);
        }
        if (metricsDeploymentId != null) {
            deploymentIds.add(metricsDeploymentId);
        }
        long readinessDrainDelayMs = appConfig != null ? appConfig.getReadinessDrainDelayMs() : 0L;
        return shutdownAsync(
                vertx,
                readinessDrainDelayMs,
                null,
                kafkaCommandConsumer,
                nodeHealthMonitor,
                sharedSessionManager,
                sharedClusterRouter,
                sharedSubscriptionManager,
                sharedRetainMessageStore,
                sharedAclProvider,
                deploymentIds);
    }

    /**
     * Ordered shutdown helper (package-private for testing, backwards-compatible signature).
     */
    static Future<Void> shutdownAsync(Vertx targetVertx,
            KafkaCommandConsumer commandConsumer,
            NodeHealthMonitor healthMonitor,
            SessionManager sessionManager,
            List<String> deploymentIds) {
        return shutdownAsync(targetVertx, 0L, null, commandConsumer, healthMonitor,
                sessionManager, null, null, null, null, deploymentIds);
    }

    /**
     * Full phased shutdown helper (package-private for testing, backwards-compatible signature).
     */
    static Future<Void> shutdownAsync(Vertx targetVertx,
            long readinessDrainDelayMs,
            HealthProbeService healthProbeService,
            KafkaCommandConsumer commandConsumer,
            NodeHealthMonitor healthMonitor,
            SessionManager sessionManager,
            ClusterMessageRouter clusterRouter,
            RetainMessageStore retainMessageStore,
            AclProvider aclProvider,
            List<String> deploymentIds) {
        return shutdownAsync(targetVertx, readinessDrainDelayMs, healthProbeService, commandConsumer,
                healthMonitor, sessionManager, clusterRouter, null, retainMessageStore, aclProvider, deploymentIds);
    }

    /**
     * Full phased shutdown helper (package-private for testing).
     */
    static Future<Void> shutdownAsync(Vertx targetVertx,
            long readinessDrainDelayMs,
            HealthProbeService healthProbeService,
            KafkaCommandConsumer commandConsumer,
            NodeHealthMonitor healthMonitor,
            SessionManager sessionManager,
            ClusterMessageRouter clusterRouter,
            SubscriptionManager subscriptionManager,
            RetainMessageStore retainMessageStore,
            AclProvider aclProvider,
            List<String> deploymentIds) {
        if (targetVertx == null) {
            return Future.succeededFuture();
        }

        // Phase 1: Flip readiness probe to draining (HTTP 503) immediately
        if (healthProbeService != null) {
            healthProbeService.markDraining();
        }
        HealthProbeService.markSharedDraining(targetVertx);

        // Phase 2: Pre-undeploy readiness wait so load balancers stop sending new connections
        Future<Void> readinessWait;
        if (readinessDrainDelayMs > 0L) {
            log.info("Waiting {}ms for readiness drain before undeploying verticles...", readinessDrainDelayMs);
            Promise<Void> waitPromise = Promise.promise();
            targetVertx.setTimer(readinessDrainDelayMs, id -> waitPromise.complete());
            readinessWait = waitPromise.future();
        } else {
            readinessWait = Future.succeededFuture();
        }

        // Phase 3: Stop KafkaCommandConsumer
        Future<Void> step3 = readinessWait.compose(v -> commandConsumer != null
                ? commandConsumer.stop().recover(err -> {
                    log.warn("Error stopping KafkaCommandConsumer: {}", err.getMessage());
                    return Future.succeededFuture();
                })
                : Future.succeededFuture());

        // Phase 4: Undeploy verticles (closes MQTT listeners, drains QoS handshakes, flushes Kafka)
        Future<Void> step4 = step3.compose(v -> {
            if (deploymentIds == null || deploymentIds.isEmpty()) {
                return Future.succeededFuture();
            }
            Future<Void> chain = Future.succeededFuture();
            for (String deploymentId : deploymentIds) {
                if (deploymentId != null) {
                    chain = chain.compose(ignored -> targetVertx.undeploy(deploymentId).recover(err -> {
                        log.warn("Error undeploying verticle {}: {}", deploymentId, err.getMessage());
                        return Future.succeededFuture();
                    }));
                }
            }
            return chain;
        });

        // Phase 5: Stop NodeHealthMonitor and shared cluster/session managers only after verticle draining finishes
        Future<Void> step5 = step4.compose(v -> healthMonitor != null
                ? healthMonitor.stop().recover(err -> {
                    log.warn("Error stopping NodeHealthMonitor: {}", err.getMessage());
                    return Future.succeededFuture();
                })
                : Future.succeededFuture());

        Future<Void> step6 = step5.compose(v -> {
            if (clusterRouter != null) {
                clusterRouter.stop();
            }
            if (sessionManager instanceof RedisSessionManager) {
                ((RedisSessionManager) sessionManager).stop();
            }
            if (subscriptionManager != null) {
                subscriptionManager.stop();
            }
            if (retainMessageStore instanceof RedisRetainMessageStore) {
                ((RedisRetainMessageStore) retainMessageStore).stop();
            }
            if (aclProvider instanceof RedisAclProvider) {
                ((RedisAclProvider) aclProvider).stop();
            }
            HealthProbeService.clearShared(targetVertx);
            ResilientRedisClient.closeShared(targetVertx);
            org.dynabot.mqtt.ReloadableTlsManager.clearShared(targetVertx);
            return Future.succeededFuture();
        });

        // Phase 6: Close Vert.x
        return step6.compose(v -> targetVertx.close());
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
        Config hazelcastConfig = ClusterConfigLoader.loadConfig();
        HazelcastClusterManager clusterManager = new HazelcastClusterManager(hazelcastConfig);
        Vertx.builder()
                .with(options)
                .withClusterManager(clusterManager)
                .buildClustered()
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
                ? deployMetricsVerticle().onSuccess(id -> metricsDeploymentId = id)
                : Future.succeededFuture();

        // Chain deployments: Metrics -> MQTT Broker -> Admin API
        metricsFuture
                .compose(v -> deployMqttBrokerVerticles().onSuccess(id -> mqttDeploymentId = id))
                .compose(v -> deployAdminApiVerticle().onSuccess(id -> adminDeploymentId = id))
                .onSuccess(v -> {
                    // Start NodeHealthMonitor for cluster node registration and failover LWT delivery
                    if (appConfig.isClusterEnabled() && appConfig.isRedisEnabled()) {
                        NodeHealthMonitor.WillMessagePublisher willPublisher = failoverPublishHandler != null
                                ? failoverPublishHandler::publishInternal
                                : null;
                        nodeHealthMonitor = new NodeHealthMonitor(vertx, appConfig, sharedSessionManager, willPublisher);
                        nodeHealthMonitor.start();
                        log.info("NodeHealthMonitor started for cluster node registration and failover LWT delivery");
                    }

                    // Start single node-level KafkaCommandConsumer when Kafka and its consumer are enabled
                    kafkaCommandConsumer = startKafkaCommandConsumer(
                            vertx, appConfig, sharedSessionManager, sharedClusterRouter, sharedAclProvider);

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
        sharedRetainMessageStore = RetainMessageStore.create(vertx, appConfig);
        sharedAclProvider = AclProvider.create(vertx, appConfig);
        sharedOfflineMessageStore = OfflineMessageStore.create(vertx, appConfig);
        failoverPublishHandler = new PublishHandler(
                sharedSessionManager,
                sharedSubscriptionManager,
                sharedRetainMessageStore,
                sharedClusterRouter,
                sharedAclProvider,
                new OutboundMessageDelivery(sharedSessionManager, appConfig),
                sharedOfflineMessageStore,
                null);

        log.info("Initialized node-shared SessionManager, SubscriptionManager, ClusterMessageRouter, RetainMessageStore, and failover PublishHandler");
    }

    /**
     * Conditionally create and start the single node-level KafkaCommandConsumer.
     * Returns null when Kafka or the Kafka command consumer is disabled in configuration.
     */
    static KafkaCommandConsumer startKafkaCommandConsumer(
            Vertx targetVertx,
            AppConfig config,
            SessionManager sessionManager,
            ClusterMessageRouter clusterRouter) {
        return startKafkaCommandConsumer(targetVertx, config, sessionManager, clusterRouter, null);
    }

    static KafkaCommandConsumer startKafkaCommandConsumer(
            Vertx targetVertx,
            AppConfig config,
            SessionManager sessionManager,
            ClusterMessageRouter clusterRouter,
            AclProvider aclProvider) {
        if (config == null || !config.isKafkaEnabled() || !config.isKafkaConsumerEnabled()) {
            log.info("KafkaCommandConsumer is disabled (kafka.enabled={}, kafka.consumer.enabled={})",
                    config != null && config.isKafkaEnabled(),
                    config != null && config.isKafkaConsumerEnabled());
            return null;
        }
        try {
            KafkaCommandConsumer consumer = KafkaCommandConsumer.create(
                    targetVertx, config, sessionManager, clusterRouter, aclProvider);
            consumer.start()
                    .onSuccess(ignored -> log.info("KafkaCommandConsumer started (single instance per node)"))
                    .onFailure(err -> log.error("Failed to start KafkaCommandConsumer: {}", err.getMessage()));
            return consumer;
        } catch (Exception e) {
            log.error("Failed to initialize KafkaCommandConsumer: {}", e.getMessage(), e);
            return null;
        }
    }

    public static SubscriptionManager createSharedSubscriptionManager(Vertx vertx, AppConfig config) {
        SubscriptionManager subscriptionManager = SubscriptionManager.create(vertx, config);
        if (config.isRedisEnabled()) {
            try {
                subscriptionManager.setRedisClient(ResilientRedisClient.getShared(vertx, config));
                log.info("Shared SubscriptionManager connected to shared ResilientRedisClient for persistence");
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
                () -> new MqttBrokerVerticle(sharedSessionManager, sharedSubscriptionManager, sharedClusterRouter,
                        sharedRetainMessageStore),
                options);
    }

    private static Future<String> deployAdminApiVerticle() {
        log.info("Deploying AdminApiVerticle...");
        DeploymentOptions options = new DeploymentOptions()
                .setConfig(appConfig.getConfig());
        return vertx.deployVerticle(new AdminApiVerticle(null, sharedRetainMessageStore), options);
    }

    private static void logStartupComplete() {
        int adminPort = appConfig.getAdminPort();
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
