package org.dynabot.config;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Function;

/**
 * Application configuration holder.
 * Provides typed access to configuration values from application.yml
 */
@Slf4j
@Getter
public class AppConfig {

    public static final int MIN_ADMIN_API_KEY_LENGTH = 32;
    public static final long DEFAULT_READINESS_DRAIN_DELAY_MS = 5000L;
    public static final long DEFAULT_DRAIN_TIMEOUT_MS = 15000L;
    public static final long DEFAULT_SHUTDOWN_TIMEOUT_MS = 30000L;

    private final JsonObject config;

    // Server configuration
    private final int serverPort;
    private final boolean plaintextEnabled;
    private final int sslPort;
    private final int websocketPort;
    private final int maxConnections;
    private final int verticleInstances;
    private final boolean proxyProtocolEnabled;
    private final int idleTimeoutSeconds;
    private final boolean reusePort;
    private final long readinessDrainDelayMs;
    private final long drainTimeoutMs;
    private final long shutdownTimeoutMs;

    // MQTT configuration
    private final int maxMessageSize;
    private final int maxClientIdLength;
    private final int defaultQos;
    private final int keepAliveMax;
    private final int sessionExpiry;
    private final int maxInflightMessages;
    private final int maxQueuedMessages;
    private final int maxSubscriptionsPerClient;
    private final int outboundWriteQueueHighWaterMark;
    private final int backpressureDisconnectThreshold;
    private final int retainMaxEntries;
    private final long retainMaxPayloadBytes;
    private final long retainTtlSeconds;
    private final long retryIntervalMs;
    private final int maxRetries;
    private final int offlineQueueMaxSize;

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
    private final boolean kafkaProducerEnableIdempotence;
    private final int kafkaProducerMaxInFlightRequests;
    private final int kafkaProducerRetries;
    private final int kafkaProducerBatchSize;
    private final int kafkaProducerLingerMs;
    private final boolean kafkaConsumerEnabled;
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
    private final String sslKeystorePath;
    private final String sslKeystoreType;
    private final String sslTruststorePath;
    private final String sslTruststoreType;
    private final String sslTruststorePassword;
    private final String sslCaCertPath;
    private final String sslClientAuth;
    private final List<String> sslProtocols;
    private final boolean sslReloadEnabled;
    private final long sslReloadPollIntervalMs;
    private final long sslReloadDebounceMs;

    // WebSocket configuration
    private final boolean websocketEnabled;
    private final String websocketPath;
    private final boolean wssEnabled;
    private final int wssPort;

    // Auth configuration
    private final boolean authEnabled;
    private final String authProvider;
    private final boolean authAllowLegacyPlaintext;
    private final int authBcryptCost;
    private final int passwordMinLength;
    private final int passwordMaxLength;
    private final boolean passwordRequireUppercase;
    private final boolean passwordRequireLowercase;
    private final boolean passwordRequireDigit;
    private final boolean passwordRequireSpecial;

    // ACL configuration
    private final boolean aclEnabled;
    private final String aclProvider;
    private final boolean aclDefaultAllow;

    // Security configuration
    private final boolean allowInsecureDefaults;

    // Admin API configuration
    private final int adminPort;
    private final boolean adminAuthEnabled;
    private final String adminApiKey;
    private final List<AdminApiKey> adminApiKeys;
    private final int adminAuditMaxEntries;
    private final List<String> adminCorsAllowedOrigins;
    private final long adminMaxBodySize;
    private final boolean rateLimitEnabled;
    private final int maxConnectionsPerIp;
    private final int connectRatePerSecond;
    private final List<String> trustedProxies;
    private final boolean adminHttpRateLimitEnabled;
    private final int adminHttpRateLimitMaxRequests;
    private final int adminHttpRateLimitWindowSeconds;
    private final int adminHttpRateLimitMaxTrackedIps;
    private final List<String> adminHttpRateLimitTrustedProxies;
    private final boolean adminAuthLockoutEnabled;
    private final int adminAuthLockoutMaxFailures;
    private final int adminAuthLockoutFailureWindowSeconds;
    private final int adminAuthLockoutDurationSeconds;
    private final int adminAuthLockoutMaxDurationSeconds;
    private final int adminAuthLockoutMaxTrackedIps;

    private final Function<String, String> envLookup;

    public AppConfig(JsonObject config) {
        this(config, System::getenv);
    }

    public AppConfig(JsonObject config, Function<String, String> envLookup) {
        this.config = config != null ? config : new JsonObject();
        this.envLookup = envLookup != null ? envLookup : System::getenv;
        Function<String, String> env = this.envLookup;

        JsonObject dynamq = this.config.getJsonObject("dynamq", new JsonObject());

        // Server
        JsonObject server = dynamq.getJsonObject("server", new JsonObject());
        this.serverPort = resolvePortEnv(env, "MQTT_PORT", server.getInteger("port", 1883));
        this.plaintextEnabled = server.getBoolean("plaintext-enabled", true);
        this.sslPort = server.getInteger("ssl-port", 8883);
        this.websocketPort = server.getInteger("websocket-port", 8083);
        this.maxConnections = server.getInteger("max-connections", 150000);
        this.verticleInstances = server.getInteger("verticle-instances",
                Runtime.getRuntime().availableProcessors());
        this.proxyProtocolEnabled = server.getBoolean("proxy-protocol-enabled", false);
        this.idleTimeoutSeconds = Math.max(0, server.getInteger("idle-timeout-seconds", 450));
        this.reusePort = server.getBoolean("reuse-port", true);
        this.readinessDrainDelayMs = Math.max(0L, server.getLong("readiness-drain-delay-ms", DEFAULT_READINESS_DRAIN_DELAY_MS));
        this.drainTimeoutMs = Math.max(0L, server.getLong("drain-timeout-ms", DEFAULT_DRAIN_TIMEOUT_MS));
        this.shutdownTimeoutMs = Math.max(0L, server.getLong("shutdown-timeout-ms", DEFAULT_SHUTDOWN_TIMEOUT_MS));
        if (this.shutdownTimeoutMs > 0L && this.shutdownTimeoutMs <= (this.readinessDrainDelayMs + this.drainTimeoutMs)) {
            log.warn("Configured dynamq.server.shutdown-timeout-ms ({}ms) should exceed readiness-drain-delay-ms ({}ms) + drain-timeout-ms ({}ms)",
                    this.shutdownTimeoutMs, this.readinessDrainDelayMs, this.drainTimeoutMs);
        }

        // MQTT
        JsonObject mqtt = dynamq.getJsonObject("mqtt", new JsonObject());
        this.maxMessageSize = mqtt.getInteger("max-message-size", 65536);
        this.maxClientIdLength = Math.max(23, mqtt.getInteger("max-client-id-length", 128));
        this.defaultQos = mqtt.getInteger("default-qos", 1);
        this.keepAliveMax = mqtt.getInteger("keep-alive-max", 300);
        this.sessionExpiry = mqtt.getInteger("session-expiry", 86400);
        this.maxInflightMessages = mqtt.getInteger("max-inflight-messages", 20);
        this.maxQueuedMessages = mqtt.getInteger("max-queued-messages", 1000);
        this.maxSubscriptionsPerClient = Math.max(0, mqtt.getInteger("max-subscriptions-per-client", 1000));
        this.outboundWriteQueueHighWaterMark = Math.max(1, mqtt.getInteger("outbound-write-queue-high-water-mark", 256));
        this.backpressureDisconnectThreshold = Math.max(0, mqtt.getInteger("backpressure-disconnect-threshold", 100));
        this.retainMaxEntries = Math.max(1, mqtt.getInteger("retain-max-entries", 10000));
        this.retainMaxPayloadBytes = Math.max(1024L, mqtt.getLong("retain-max-payload-bytes", 64L * 1024L * 1024L));
        this.retainTtlSeconds = Math.max(0L, mqtt.getLong("retain-ttl-seconds", 86400L));
        this.retryIntervalMs = mqtt.getLong("retry-interval-ms", 10000L);
        this.maxRetries = mqtt.getInteger("max-retries", 3);
        this.offlineQueueMaxSize = mqtt.getInteger("offline-queue-max-size", 1000);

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
        this.kafkaBootstrapServers = resolveEnvVar(kafka.getString("bootstrap-servers", "localhost:9092"));
        this.kafkaTopicPrefix = kafka.getString("topic-prefix", "dynamq.");

        JsonObject producer = kafka.getJsonObject("producer", new JsonObject());
        this.kafkaProducerAcks = producer.getString("acks", "all");
        this.kafkaProducerEnableIdempotence = producer.getBoolean("enable-idempotence", true);
        this.kafkaProducerMaxInFlightRequests = producer.getInteger("max-in-flight-requests", 5);
        this.kafkaProducerRetries = producer.getInteger("retries", 3);
        this.kafkaProducerBatchSize = producer.getInteger("batch-size", 16384);
        this.kafkaProducerLingerMs = producer.getInteger("linger-ms", 5);

        JsonObject consumer = kafka.getJsonObject("consumer", new JsonObject());
        this.kafkaConsumerEnabled = consumer.getBoolean("enabled", true);
        this.kafkaConsumerGroupId = consumer.getString("group-id", "dynamq-broker");
        this.kafkaConsumerAutoOffsetReset = consumer.getString("auto-offset-reset", "latest");
        this.kafkaConsumerEnableAutoCommit = consumer.getBoolean("enable-auto-commit", false);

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
        this.sslKeystorePath = resolveEnvVar(ssl.getString("keystore-path", ""), env);
        this.sslKeystoreType = resolveEnvVar(ssl.getString("keystore-type", "PKCS12"), env);
        this.sslTruststorePath = resolveEnvVar(ssl.getString("truststore-path", ""), env);
        this.sslTruststoreType = resolveEnvVar(ssl.getString("truststore-type", "PEM"), env);
        this.sslTruststorePassword = resolveEnvVar(ssl.getString("truststore-password", ""), env);
        this.sslCaCertPath = resolveEnvVar(ssl.getString("ca-cert-path", ""), env);
        this.sslClientAuth = ssl.getString("client-auth", "none");
        this.sslProtocols = parseProtocols(ssl.getJsonArray("protocols"));
        JsonObject sslReload = ssl.getJsonObject("reload", new JsonObject());
        this.sslReloadEnabled = sslReload.getBoolean("enabled", true);
        this.sslReloadPollIntervalMs = Math.max(0L, sslReload.getLong("poll-interval-ms", 30000L));
        this.sslReloadDebounceMs = Math.max(0L, sslReload.getLong("debounce-ms", 1000L));

        // WebSocket
        JsonObject websocket = dynamq.getJsonObject("websocket", new JsonObject());
        this.websocketEnabled = websocket.getBoolean("enabled", false);
        this.websocketPath = websocket.getString("path", "/mqtt");
        this.wssEnabled = websocket.getBoolean("wss-enabled",
                websocket.getBoolean("ssl-enabled", false));
        this.wssPort = websocket.getInteger("wss-port",
                websocket.getInteger("ssl-port", server.getInteger("wss-port", 8084)));

        // Auth (fail-closed defaults)
        JsonObject auth = dynamq.getJsonObject("auth", new JsonObject());
        this.authEnabled = auth.getBoolean("enabled", true);
        String resolvedAuthProvider = resolveEnvVar(auth.getString("provider", "simple"), env);
        this.authProvider = (resolvedAuthProvider == null || resolvedAuthProvider.isBlank())
                ? "simple" : resolvedAuthProvider.trim();
        this.authAllowLegacyPlaintext = auth.getBoolean("allow-legacy-plaintext", false);
        this.authBcryptCost = auth.getInteger("bcrypt-cost", 12);
        JsonObject passwordPolicy = auth.getJsonObject("password-policy", new JsonObject());
        this.passwordMinLength = Math.max(1, passwordPolicy.getInteger("min-length", 12));
        this.passwordMaxLength = Math.max(this.passwordMinLength, passwordPolicy.getInteger("max-length", 128));
        this.passwordRequireUppercase = passwordPolicy.getBoolean("require-uppercase", true);
        this.passwordRequireLowercase = passwordPolicy.getBoolean("require-lowercase", true);
        this.passwordRequireDigit = passwordPolicy.getBoolean("require-digit", true);
        this.passwordRequireSpecial = passwordPolicy.getBoolean("require-special", true);

        // ACL (fail-closed defaults)
        JsonObject acl = dynamq.getJsonObject("acl", new JsonObject());
        this.aclEnabled = acl.getBoolean("enabled", true);
        String resolvedAclProvider = resolveEnvVar(acl.getString("provider", "simple"), env);
        this.aclProvider = (resolvedAclProvider == null || resolvedAclProvider.isBlank())
                ? "simple" : resolvedAclProvider.trim();
        this.aclDefaultAllow = acl.getBoolean("default-allow", false);

        // Security opt-in
        JsonObject security = dynamq.getJsonObject("security", new JsonObject());
        this.allowInsecureDefaults = security.getBoolean("allow-insecure-defaults", false);

        // Admin API (fail-closed defaults)
        JsonObject admin = dynamq.getJsonObject("admin", new JsonObject());
        this.adminPort = resolvePortEnv(env, "ADMIN_PORT", admin.getInteger("port", 8080));
        this.adminMaxBodySize = admin.getLong("max-body-size", 1024L * 1024L);
        this.adminCorsAllowedOrigins = parseCorsAllowedOrigins(admin);
        JsonObject adminAuth = admin.getJsonObject("auth", new JsonObject());
        this.adminAuthEnabled = adminAuth.getBoolean("enabled", true);
        this.adminApiKey = resolveEnvVar(adminAuth.getString("api-key", ""), env);
        this.adminApiKeys = parseAdminApiKeys(adminAuth, this.adminApiKey, env);
        JsonObject adminAudit = admin.getJsonObject("audit", new JsonObject());
        this.adminAuditMaxEntries = Math.max(1, adminAudit.getInteger("max-entries", 10000));
        JsonObject rateLimit = admin.getJsonObject("rate-limit", new JsonObject());
        this.rateLimitEnabled = rateLimit.getBoolean("enabled", false);
        this.maxConnectionsPerIp = rateLimit.getInteger("max-connections-per-ip", 100);
        this.connectRatePerSecond = rateLimit.getInteger("connect-rate-per-second", 50);
        this.trustedProxies = parseStringList(rateLimit.getValue("trusted-proxies"));

        JsonObject httpRateLimit = admin.getJsonObject("http-rate-limit", new JsonObject());
        this.adminHttpRateLimitEnabled = httpRateLimit.getBoolean("enabled", true);
        this.adminHttpRateLimitMaxRequests = Math.max(1, httpRateLimit.getInteger("max-requests", 120));
        this.adminHttpRateLimitWindowSeconds = Math.max(1, httpRateLimit.getInteger("window-seconds", 60));
        this.adminHttpRateLimitMaxTrackedIps = Math.max(1, httpRateLimit.getInteger("max-tracked-ips", 10000));
        List<String> httpTrustedProxies = httpRateLimit.containsKey("trusted-proxies")
                ? parseStringList(httpRateLimit.getValue("trusted-proxies"))
                : this.trustedProxies;
        this.adminHttpRateLimitTrustedProxies = httpTrustedProxies;

        JsonObject authLockout = adminAuth.getJsonObject("lockout", new JsonObject());
        this.adminAuthLockoutEnabled = authLockout.getBoolean("enabled", true);
        this.adminAuthLockoutMaxFailures = Math.max(1, authLockout.getInteger("max-failures", 5));
        this.adminAuthLockoutFailureWindowSeconds = Math.max(1, authLockout.getInteger("failure-window-seconds", 300));
        this.adminAuthLockoutDurationSeconds = Math.max(1, authLockout.getInteger("lockout-duration-seconds", 300));
        this.adminAuthLockoutMaxDurationSeconds = Math.max(
                this.adminAuthLockoutDurationSeconds,
                authLockout.getInteger("max-lockout-duration-seconds", 3600));
        this.adminAuthLockoutMaxTrackedIps = Math.max(1, authLockout.getInteger("max-tracked-ips", 10000));

        validateSecurityConfig();

        log.info(
                "Configuration loaded: nodeName={}, port={}, adminPort={}, plaintext={}, ssl={}, websocket={}, wss={}, auth={}, acl={}, cluster={}, redis={}, kafka={}, adminAuth={}",
                nodeName, serverPort, adminPort, plaintextEnabled, sslEnabled, websocketEnabled, wssEnabled,
                authEnabled, aclEnabled, clusterEnabled, redisEnabled, kafkaEnabled, adminAuthEnabled);
    }

    private List<String> parseProtocols(JsonArray protocolsArray) {
        if (protocolsArray == null || protocolsArray.isEmpty()) {
            return List.of("TLSv1.2", "TLSv1.3");
        }
        List<String> protocols = new ArrayList<>();
        for (int i = 0; i < protocolsArray.size(); i++) {
            String protocol = protocolsArray.getString(i);
            if (protocol != null && !protocol.isBlank()) {
                protocols.add(protocol.trim());
            }
        }
        return Collections.unmodifiableList(protocols);
    }

    private List<AdminApiKey> parseAdminApiKeys(JsonObject adminAuth, String legacyApiKey,
            Function<String, String> env) {
        List<AdminApiKey> keys = new ArrayList<>();
        if (legacyApiKey != null && !legacyApiKey.isBlank()) {
            keys.add(new AdminApiKey("default-admin", legacyApiKey, AdminRole.ADMIN));
        }

        JsonArray configuredKeys = adminAuth.getJsonArray("keys");
        if (configuredKeys != null) {
            for (int i = 0; i < configuredKeys.size(); i++) {
                Object rawEntry = configuredKeys.getValue(i);
                if (!(rawEntry instanceof JsonObject entry)) {
                    continue;
                }
                String resolvedKey = resolveEnvVar(entry.getString("key", ""), env);
                if (resolvedKey == null || resolvedKey.isBlank()) {
                    continue;
                }
                String resolvedName = resolveEnvVar(entry.getString("name", ""), env);
                if (resolvedName == null || resolvedName.isBlank()) {
                    resolvedName = "key-" + (i + 1);
                }
                String rawRole = resolveEnvVar(entry.getString("role", AdminRole.VIEWER.name()), env);
                AdminRole role;
                try {
                    role = AdminRole.fromString(rawRole);
                } catch (IllegalArgumentException e) {
                    throw new IllegalStateException(
                            "Invalid role configured for dynamq.admin.auth.keys[" + i + "]: " + e.getMessage(), e);
                }
                keys.add(new AdminApiKey(resolvedName.trim(), resolvedKey, role));
            }
        }
        return Collections.unmodifiableList(keys);
    }

    private void validateSecurityConfig() {
        if (adminAuthEnabled) {
            if (adminApiKeys.isEmpty()) {
                throw new IllegalStateException(
                        "Admin API authentication is enabled (dynamq.admin.auth.enabled=true) but no API key is configured. "
                                + "Set ADMIN_API_KEY, dynamq.admin.auth.api-key, or dynamq.admin.auth.keys to a secret of at least "
                                + MIN_ADMIN_API_KEY_LENGTH + " characters.");
            }
            for (AdminApiKey entry : adminApiKeys) {
                if (entry.key().trim().length() < MIN_ADMIN_API_KEY_LENGTH) {
                    throw new IllegalStateException(
                            "Admin API key '" + entry.name() + "' must be at least " + MIN_ADMIN_API_KEY_LENGTH
                                    + " characters when dynamq.admin.auth.enabled=true. "
                                    + "Set ADMIN_API_KEY, dynamq.admin.auth.api-key, or dynamq.admin.auth.keys to a stronger secret.");
                }
            }
        }

        if (adminCorsAllowedOrigins.contains("*")) {
            throw new IllegalStateException(
                    "Wildcard CORS origin '*' is not allowed in dynamq.admin.cors.allowed-origins. "
                            + "Configure explicit trusted origins or leave empty for same-origin only.");
        }

        if (!allowInsecureDefaults) {
            if (!authEnabled) {
                throw new IllegalStateException(
                        "MQTT authentication is disabled (dynamq.auth.enabled=false). "
                                + "Enable authentication or explicitly set dynamq.security.allow-insecure-defaults=true for local development.");
            }
            if (!aclEnabled) {
                throw new IllegalStateException(
                        "MQTT ACL is disabled (dynamq.acl.enabled=false). "
                                + "Enable ACL or explicitly set dynamq.security.allow-insecure-defaults=true for local development.");
            }
            if (!adminAuthEnabled) {
                throw new IllegalStateException(
                        "Admin API authentication is disabled (dynamq.admin.auth.enabled=false). "
                                + "Enable Admin API authentication or explicitly set dynamq.security.allow-insecure-defaults=true for local development.");
            }
        } else if (!authEnabled || !aclEnabled || !adminAuthEnabled) {
            log.warn("Starting with insecure defaults enabled (dynamq.security.allow-insecure-defaults=true): auth={}, acl={}, adminAuth={}",
                    authEnabled, aclEnabled, adminAuthEnabled);
        }
    }

    private List<String> parseCorsAllowedOrigins(JsonObject admin) {
        Object rawOrigins = null;
        JsonObject cors = admin.getJsonObject("cors");
        if (cors != null && cors.containsKey("allowed-origins")) {
            rawOrigins = cors.getValue("allowed-origins");
        } else if (admin.containsKey("cors-allowed-origins")) {
            rawOrigins = admin.getValue("cors-allowed-origins");
        }

        List<String> origins = new ArrayList<>();
        if (rawOrigins != null) {
            if (rawOrigins instanceof JsonArray) {
                JsonArray arr = (JsonArray) rawOrigins;
                for (int i = 0; i < arr.size(); i++) {
                    Object item = arr.getValue(i);
                    if (item != null) {
                        addResolvedOrigins(origins, item.toString());
                    }
                }
            } else {
                addResolvedOrigins(origins, rawOrigins.toString());
            }
        }

        if (origins.isEmpty()) {
            String fallbackEnv = envLookup.apply("ADMIN_CORS_ORIGINS");
            if (fallbackEnv != null && !fallbackEnv.isBlank()) {
                addResolvedOrigins(origins, fallbackEnv);
            }
        }

        return Collections.unmodifiableList(origins);
    }

    private void addResolvedOrigins(List<String> origins, String rawValue) {
        String resolved = resolveEnvVar(rawValue);
        if (resolved == null || resolved.isBlank()) {
            return;
        }
        for (String part : resolved.split(",")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                origins.add(trimmed);
            }
        }
    }

    /**
     * Resolve environment variable placeholders like ${VAR:default} using this config's env lookup.
     */
    public String resolveEnv(String value) {
        return resolveEnvVar(value, this.envLookup);
    }

    /**
     * Look up an environment variable using this config's env lookup.
     */
    public String getEnv(String name) {
        return name != null ? this.envLookup.apply(name) : null;
    }

    private String resolveEnvVar(String value) {
        return resolveEnvVar(value, this.envLookup);
    }

    /**
     * Resolve environment variable placeholders like ${VAR:default}
     */
    private String resolveEnvVar(String value, Function<String, String> envLookup) {
        if (value == null || !value.contains("${")) {
            return value;
        }

        StringBuilder result = new StringBuilder();
        int index = 0;
        while (index < value.length()) {
            int start = value.indexOf("${", index);
            if (start == -1) {
                result.append(value.substring(index));
                break;
            }
            int end = value.indexOf("}", start);
            if (end == -1) {
                result.append(value.substring(index));
                break;
            }

            result.append(value, index, start);

            String placeholder = value.substring(start + 2, end);
            String[] parts = placeholder.split(":", 2);
            String envVar = parts[0];
            String defaultValue = parts.length > 1 ? parts[1] : "";

            String envValue = envLookup.apply(envVar);
            String resolved = envValue != null ? envValue : defaultValue;
            result.append(resolved);

            index = end + 1;
        }

        return result.toString();
    }

    private List<String> parseStringList(Object value) {
        if (value instanceof JsonArray array) {
            List<String> result = new ArrayList<>();
            for (Object item : array) {
                if (item != null) {
                    String trimmed = item.toString().trim();
                    if (!trimmed.isEmpty()) {
                        result.add(trimmed);
                    }
                }
            }
            return Collections.unmodifiableList(result);
        }
        if (value instanceof String str) {
            List<String> result = new ArrayList<>();
            for (String part : str.split(",")) {
                String trimmed = part.trim();
                if (!trimmed.isEmpty()) {
                    result.add(trimmed);
                }
            }
            return Collections.unmodifiableList(result);
        }
        return Collections.emptyList();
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
