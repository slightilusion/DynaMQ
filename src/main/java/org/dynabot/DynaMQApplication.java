package org.dynabot;

import com.hazelcast.config.Config;
import io.micrometer.prometheus.PrometheusConfig;
import io.micrometer.prometheus.PrometheusMeterRegistry;
import io.vertx.config.ConfigRetriever;
import io.vertx.config.ConfigRetrieverOptions;
import io.vertx.config.ConfigStoreOptions;
import io.vertx.core.*;
import io.vertx.core.json.JsonObject;
import io.vertx.micrometer.MicrometerMetricsOptions;
import io.vertx.micrometer.VertxPrometheusOptions;
import io.vertx.spi.cluster.hazelcast.HazelcastClusterManager;
import lombok.extern.slf4j.Slf4j;
import org.dynabot.admin.AdminApiVerticle;
import org.dynabot.cluster.ClusterConfigLoader;
import org.dynabot.cluster.NodeHealthMonitor;
import org.dynabot.config.AppConfig;
import org.dynabot.kafka.KafkaCommandConsumer;
import org.dynabot.metrics.MetricsVerticle;
import org.dynabot.mqtt.MqttBrokerVerticle;
import org.dynabot.session.RedisSessionManager;
import org.dynabot.session.ResilientRedisClient;
import org.dynabot.session.SessionManager;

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
    private static KafkaCommandConsumer kafkaCommandConsumer;
    private static SessionManager nodeSessionManager;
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
                    appConfig = new AppConfig(config);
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
                    long shutdownTimeout = 10000; // 10 seconds
                    shutdownAsync()
                            .toCompletionStage()
                            .toCompletableFuture()
                            .get(shutdownTimeout, TimeUnit.MILLISECONDS);

                    log.info("Graceful shutdown completed successfully");
                } catch (Exception e) {
                    log.error("Error during graceful shutdown: {}", e.getMessage());
                }
            }
        }, "DynaMQ-Shutdown-Hook"));

        log.info("Shutdown hook registered for graceful shutdown");
    }

    /**
     * Perform ordered asynchronous graceful shutdown:
     * 1. Stop node-level KafkaCommandConsumer
     * 2. Stop NodeHealthMonitor and await Redis unregistration
     * 3. Undeploy verticles (closes HTTP/MQTT/SSL/WS listeners and Kafka producers)
     * 4. Close shared ResilientRedisClient
     * 5. Close Vert.x instance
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
        return shutdownAsync(vertx, kafkaCommandConsumer, nodeHealthMonitor, nodeSessionManager, deploymentIds);
    }

    /**
     * Ordered shutdown helper (package-private/public for testing).
     */
    static Future<Void> shutdownAsync(Vertx targetVertx,
            KafkaCommandConsumer commandConsumer,
            NodeHealthMonitor healthMonitor,
            SessionManager sessionManager,
            List<String> deploymentIds) {
        if (targetVertx == null) {
            return Future.succeededFuture();
        }

        // Step 1: Stop KafkaCommandConsumer
        Future<Void> step1 = commandConsumer != null
                ? commandConsumer.stop().recover(err -> {
                    log.warn("Error stopping KafkaCommandConsumer: {}", err.getMessage());
                    return Future.succeededFuture();
                })
                : Future.succeededFuture();

        // Step 2: Stop NodeHealthMonitor (await Redis unregistration before closing Redis/Vert.x)
        Future<Void> step2 = step1.compose(v -> healthMonitor != null
                ? healthMonitor.stop().recover(err -> {
                    log.warn("Error stopping NodeHealthMonitor: {}", err.getMessage());
                    return Future.succeededFuture();
                })
                : Future.succeededFuture());

        // Step 3: Stop node-level SessionManager pub/sub if applicable, then undeploy verticles
        Future<Void> step3 = step2.compose(v -> {
            if (sessionManager instanceof RedisSessionManager) {
                ((RedisSessionManager) sessionManager).stop();
            }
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

        // Step 4: Close shared Redis client
        Future<Void> step4 = step3.compose(v -> {
            ResilientRedisClient.closeShared(targetVertx);
            return Future.succeededFuture();
        });

        // Step 5: Close Vert.x
        return step4.compose(v -> targetVertx.close());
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
        // Deploy Metrics Verticle first if enabled
        Future<String> metricsFuture = appConfig.isMetricsEnabled()
                ? deployMetricsVerticle().onSuccess(id -> metricsDeploymentId = id)
                : Future.succeededFuture();

        // Chain deployments: Metrics -> MQTT Broker -> Admin API
        metricsFuture
                .compose(v -> deployMqttBrokerVerticles().onSuccess(id -> mqttDeploymentId = id))
                .compose(v -> deployAdminApiVerticle().onSuccess(id -> adminDeploymentId = id))
                .onSuccess(v -> {
                    boolean needNodeSessionManager = (appConfig.isClusterEnabled() && appConfig.isRedisEnabled())
                            || appConfig.isKafkaEnabled();
                    if (needNodeSessionManager) {
                        nodeSessionManager = SessionManager.create(vertx, appConfig);
                    }

                    // Start NodeHealthMonitor for cluster node registration
                    if (appConfig.isClusterEnabled() && appConfig.isRedisEnabled()) {
                        nodeHealthMonitor = new NodeHealthMonitor(vertx, appConfig, nodeSessionManager);
                        nodeHealthMonitor.start();
                        log.info("NodeHealthMonitor started for cluster node registration");
                    }

                    // Start single node-level KafkaCommandConsumer when Kafka is enabled
                    if (appConfig.isKafkaEnabled()) {
                        kafkaCommandConsumer = new KafkaCommandConsumer(vertx, appConfig, nodeSessionManager);
                        kafkaCommandConsumer.start()
                                .onSuccess(ignored -> log.info("KafkaCommandConsumer started (single instance per node)"))
                                .onFailure(err -> log.error("Failed to start KafkaCommandConsumer: {}", err.getMessage()));
                    }

                    logStartupComplete();
                })
                .onFailure(DynaMQApplication::handleDeploymentFailure);
    }

    private static Future<String> deployMetricsVerticle() {
        log.info("Deploying MetricsVerticle...");
        DeploymentOptions options = new DeploymentOptions()
                .setConfig(appConfig.getConfig());
        return vertx.deployVerticle(new MetricsVerticle(), options);
    }

    private static Future<String> deployMqttBrokerVerticles() {
        log.info("Deploying {} MqttBrokerVerticle instances...", appConfig.getVerticleInstances());

        DeploymentOptions options = new DeploymentOptions()
                .setInstances(appConfig.getVerticleInstances())
                .setConfig(appConfig.getConfig());

        return vertx.deployVerticle(MqttBrokerVerticle.class.getName(), options);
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
