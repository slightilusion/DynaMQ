package org.dynabot.config;

import io.vertx.core.json.JsonObject;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.function.Function;

/**
 * Application configuration holder.
 * Provides typed access to configuration values from application.yml
 */
@Slf4j
@Getter
public class AppConfig {

    private final JsonObject config;

    // Server configuration
    private final int serverPort;
    private final int sslPort;
    private final int websocketPort;
    private final int maxConnections;
    private final int verticleInstances;

    // MQTT configuration
    private final int maxMessageSize;
    private final int defaultQos;
    private final int keepAliveMax;
    private final int sessionExpiry;

    // Cluster configuration
    private final boolean clusterEnabled;
    private final String clusterType;
    private final String nodeName;

    // Redis configuration
    private final boolean redisEnabled;
    private final String redisConnectionString;
    private final int redisMaxPoolSize;
    private final int redisMaxWaitingHandlers;

    // Kafka configuration
    private final boolean kafkaEnabled;
    private final String kafkaBootstrapServers;
    private final String kafkaTopicPrefix;
    private final String kafkaProducerAcks;
    private final int kafkaProducerRetries;
    private final int kafkaProducerBatchSize;
    private final int kafkaProducerLingerMs;
    private final String kafkaConsumerGroupId;
    private final String kafkaConsumerAutoOffsetReset;
    private final boolean kafkaConsumerEnableAutoCommit;

    // Metrics configuration
    private final boolean metricsEnabled;
    private final int metricsPort;
    private final String metricsPath;

    // SSL configuration
    private final boolean sslEnabled;
    private final String sslCertPath;
    private final String sslKeyPath;
    private final String sslKeyPassword;
    private final String sslClientAuth;

    // WebSocket configuration
    private final boolean websocketEnabled;
    private final String websocketPath;

    // Auth configuration
    private final boolean authEnabled;
    private final String authProvider;

    // ACL configuration
    private final boolean aclEnabled;
    private final String aclProvider;
    private final boolean aclDefaultAllow;

    // Admin API configuration
    private final int adminPort;
    private final boolean adminAuthEnabled;
    private final String adminApiKey;
    private final boolean rateLimitEnabled;
    private final int maxConnectionsPerIp;
    private final int connectRatePerSecond;

    public AppConfig(JsonObject config) {
        this(config, System::getenv);
    }

    AppConfig(JsonObject config, Function<String, String> envLookup) {
        this.config = config != null ? config : new JsonObject();
        Function<String, String> env = envLookup != null ? envLookup : System::getenv;

        JsonObject dynamq = this.config.getJsonObject("dynamq", new JsonObject());

        // Server
        JsonObject server = dynamq.getJsonObject("server", new JsonObject());
        this.serverPort = resolvePortEnv(env, "MQTT_PORT", server.getInteger("port", 1883));
        this.sslPort = server.getInteger("ssl-port", 8883);
        this.websocketPort = server.getInteger("websocket-port", 8083);
        this.maxConnections = server.getInteger("max-connections", 150000);
        this.verticleInstances = server.getInteger("verticle-instances",
                Runtime.getRuntime().availableProcessors());

        // MQTT
        JsonObject mqtt = dynamq.getJsonObject("mqtt", new JsonObject());
        this.maxMessageSize = mqtt.getInteger("max-message-size", 65536);
        this.defaultQos = mqtt.getInteger("default-qos", 1);
        this.keepAliveMax = mqtt.getInteger("keep-alive-max", 300);
        this.sessionExpiry = mqtt.getInteger("session-expiry", 86400);

        // Cluster
        JsonObject cluster = dynamq.getJsonObject("cluster", new JsonObject());
        this.clusterEnabled = cluster.getBoolean("enabled", false);
        this.clusterType = cluster.getString("type", "hazelcast");
        String configuredNodeName = resolveEnvVar(cluster.getString("node-name", "${HOSTNAME:node-1}"), env);
        String envNodeName = env.apply("NODE_NAME");
        this.nodeName = (envNodeName != null && !envNodeName.isBlank()) ? envNodeName.trim() : configuredNodeName;

        // Redis
        JsonObject redis = dynamq.getJsonObject("redis", new JsonObject());
        this.redisEnabled = redis.getBoolean("enabled", true);
        String baseRedisConnection = resolveEnvVar(
                redis.getString("connection-string", "redis://localhost:6379"), env);
        this.redisConnectionString = resolveRedisConnectionString(baseRedisConnection, env);
        this.redisMaxPoolSize = redis.getInteger("max-pool-size", 32);
        this.redisMaxWaitingHandlers = redis.getInteger("max-waiting-handlers", 64);

        // Kafka
        JsonObject kafka = dynamq.getJsonObject("kafka", new JsonObject());
        this.kafkaEnabled = kafka.getBoolean("enabled", true);
        this.kafkaBootstrapServers = kafka.getString("bootstrap-servers", "localhost:9092");
        this.kafkaTopicPrefix = kafka.getString("topic-prefix", "dynamq.");

        JsonObject producer = kafka.getJsonObject("producer", new JsonObject());
        this.kafkaProducerAcks = producer.getString("acks", "1");
        this.kafkaProducerRetries = producer.getInteger("retries", 3);
        this.kafkaProducerBatchSize = producer.getInteger("batch-size", 16384);
        this.kafkaProducerLingerMs = producer.getInteger("linger-ms", 5);

        JsonObject consumer = kafka.getJsonObject("consumer", new JsonObject());
        this.kafkaConsumerGroupId = consumer.getString("group-id", "dynamq-broker");
        this.kafkaConsumerAutoOffsetReset = consumer.getString("auto-offset-reset", "latest");
        this.kafkaConsumerEnableAutoCommit = consumer.getBoolean("enable-auto-commit", true);

        // Metrics
        JsonObject metrics = dynamq.getJsonObject("metrics", new JsonObject());
        this.metricsEnabled = metrics.getBoolean("enabled", true);
        this.metricsPort = metrics.getInteger("port", 9090);
        this.metricsPath = metrics.getString("path", "/metrics");

        // SSL
        JsonObject ssl = dynamq.getJsonObject("ssl", new JsonObject());
        this.sslEnabled = ssl.getBoolean("enabled", false);
        this.sslCertPath = resolveEnvVar(ssl.getString("cert-path", "certs/server.crt"), env);
        this.sslKeyPath = resolveEnvVar(ssl.getString("key-path", "certs/server.key"), env);
        this.sslKeyPassword = resolveEnvVar(ssl.getString("key-password", ""), env);
        this.sslClientAuth = ssl.getString("client-auth", "none");

        // WebSocket
        JsonObject websocket = dynamq.getJsonObject("websocket", new JsonObject());
        this.websocketEnabled = websocket.getBoolean("enabled", false);
        this.websocketPath = websocket.getString("path", "/mqtt");

        // Auth
        JsonObject auth = dynamq.getJsonObject("auth", new JsonObject());
        this.authEnabled = auth.getBoolean("enabled", false);
        this.authProvider = auth.getString("provider", "simple");

        // ACL
        JsonObject acl = dynamq.getJsonObject("acl", new JsonObject());
        this.aclEnabled = acl.getBoolean("enabled", false);
        this.aclProvider = acl.getString("provider", "simple");
        this.aclDefaultAllow = acl.getBoolean("default-allow", true);

        // Admin API
        JsonObject admin = dynamq.getJsonObject("admin", new JsonObject());
        this.adminPort = resolvePortEnv(env, "ADMIN_PORT", admin.getInteger("port", 8080));
        JsonObject adminAuth = admin.getJsonObject("auth", new JsonObject());
        this.adminAuthEnabled = adminAuth.getBoolean("enabled", false);
        this.adminApiKey = resolveEnvVar(adminAuth.getString("api-key", "dynamq-admin-secret-key"), env);
        JsonObject rateLimit = admin.getJsonObject("rate-limit", new JsonObject());
        this.rateLimitEnabled = rateLimit.getBoolean("enabled", false);
        this.maxConnectionsPerIp = rateLimit.getInteger("max-connections-per-ip", 100);
        this.connectRatePerSecond = rateLimit.getInteger("connect-rate-per-second", 50);

        log.info(
                "Configuration loaded: nodeName={}, port={}, adminPort={}, ssl={}, websocket={}, auth={}, acl={}, cluster={}, redis={}, kafka={}, adminAuth={}",
                nodeName, serverPort, adminPort, sslEnabled, websocketEnabled, authEnabled, aclEnabled, clusterEnabled,
                redisEnabled, kafkaEnabled, adminAuthEnabled);
    }

    /**
     * Resolve environment variable placeholders like ${VAR:default}
     */
    private String resolveEnvVar(String value, Function<String, String> envLookup) {
        if (value == null || !value.contains("${")) {
            return value;
        }

        String result = value;
        int start = result.indexOf("${");
        while (start != -1) {
            int end = result.indexOf("}", start);
            if (end == -1) {
                break;
            }

            String placeholder = result.substring(start + 2, end);
            String[] parts = placeholder.split(":", 2);
            String envVar = parts[0];
            String defaultValue = parts.length > 1 ? parts[1] : "";

            String envValue = envLookup.apply(envVar);
            String resolved = envValue != null ? envValue : defaultValue;

            result = result.substring(0, start) + resolved + result.substring(end + 1);
            start = result.indexOf("${", start + resolved.length());
        }
        return result;
    }

    private int resolvePortEnv(Function<String, String> envLookup, String envName, int defaultPort) {
        String envValue = envLookup.apply(envName);
        if (envValue == null || envValue.isBlank()) {
            return defaultPort;
        }
        try {
            int parsed = Integer.parseInt(envValue.trim());
            if (parsed >= 1 && parsed <= 65535) {
                return parsed;
            }
            log.warn("Ignoring out-of-range {} value '{}'; using default {}", envName, envValue, defaultPort);
        } catch (NumberFormatException e) {
            log.warn("Ignoring invalid {} value '{}'; using default {}", envName, envValue, defaultPort);
        }
        return defaultPort;
    }

    private String resolveRedisConnectionString(String baseConnectionString, Function<String, String> envLookup) {
        String redisHost = envLookup.apply("REDIS_HOST");
        String redisPortStr = envLookup.apply("REDIS_PORT");

        boolean hasHost = redisHost != null && !redisHost.isBlank();
        boolean hasPort = redisPortStr != null && !redisPortStr.isBlank();

        if (!hasHost && !hasPort) {
            return baseConnectionString;
        }

        String scheme = "redis";
        String userInfo = null;
        String host = "localhost";
        int port = 6379;
        String path = "";

        if (baseConnectionString != null && !baseConnectionString.isBlank()) {
            try {
                URI uri = new URI(baseConnectionString);
                if (uri.getScheme() != null) {
                    scheme = uri.getScheme();
                }
                userInfo = uri.getRawUserInfo();
                if (uri.getHost() != null) {
                    host = uri.getHost();
                }
                if (uri.getPort() > 0) {
                    port = uri.getPort();
                }
                if (uri.getRawPath() != null) {
                    path = uri.getRawPath();
                }
            } catch (URISyntaxException e) {
                log.warn("Invalid base Redis connection string '{}'; falling back to defaults", baseConnectionString);
            }
        }

        if (hasHost) {
            host = redisHost.trim();
        }
        if (hasPort) {
            port = resolvePortEnv(envLookup, "REDIS_PORT", port);
        }

        StringBuilder sb = new StringBuilder();
        sb.append(scheme).append("://");
        if (userInfo != null && !userInfo.isEmpty()) {
            sb.append(userInfo).append("@");
        }
        sb.append(host).append(":").append(port);
        if (!path.isEmpty()) {
            sb.append(path);
        }
        return sb.toString();
    }
}
