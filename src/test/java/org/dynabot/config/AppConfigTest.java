package org.dynabot.config;

import io.vertx.config.ConfigRetriever;
import io.vertx.config.ConfigRetrieverOptions;
import io.vertx.config.ConfigStoreOptions;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(VertxExtension.class)
class AppConfigTest {

    private static final String VALID_TEST_KEY = "strong-secret-key-0123456789abcdef";

    private JsonObject minimalSecureConfig(String apiKey) {
        return new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("admin", new JsonObject()
                                .put("auth", new JsonObject()
                                        .put("api-key", apiKey))));
    }

    @Test
    void enforcesFailClosedDefaultsWhenMinimalConfigProvided() {
        AppConfig config = new AppConfig(minimalSecureConfig(VALID_TEST_KEY), k -> null);

        assertTrue(config.isAuthEnabled());
        assertTrue(config.isAclEnabled());
        assertFalse(config.isAclDefaultAllow());
        assertTrue(config.isAdminAuthEnabled());
        assertFalse(config.isAllowInsecureDefaults());
        assertEquals(VALID_TEST_KEY, config.getAdminApiKey());
        assertEquals("redis://localhost:6379", config.getRedisConnectionString());
        assertEquals("localhost:9092", config.getKafkaBootstrapServers());
        assertTrue(config.getAdminCorsAllowedOrigins().isEmpty());
        assertEquals(1024L * 1024L, config.getAdminMaxBodySize());
    }

    @Test
    void loadsDefaultsWhenConfigIsMinimal() {
        AppConfig config = new AppConfig(minimalSecureConfig(VALID_TEST_KEY), key -> null);

        assertEquals(1883, config.getServerPort());
        assertEquals(8883, config.getSslPort());
        assertEquals(8083, config.getWebsocketPort());
        assertEquals(150000, config.getMaxConnections());
        assertEquals(65536, config.getMaxMessageSize());
        assertEquals(1, config.getDefaultQos());
        assertEquals(300, config.getKeepAliveMax());
        assertEquals(86400, config.getSessionExpiry());
        assertFalse(config.isClusterEnabled());
        assertEquals("hazelcast", config.getClusterType());
        assertEquals("node-1", config.getNodeName());
        assertTrue(config.isRedisEnabled());
        assertEquals("redis://localhost:6379", config.getRedisConnectionString());
        assertEquals(8080, config.getAdminPort());
        assertTrue(config.isAdminAuthEnabled());
        assertEquals(VALID_TEST_KEY, config.getAdminApiKey());
        assertEquals(9090, config.getMetricsPort());
        assertEquals("/metrics", config.getMetricsPath());
    }

    @Test
    void resolvesRedisKafkaAdminKeyAndCorsOriginsFromEnvironment() {
        JsonObject raw = new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("redis", new JsonObject()
                                .put("connection-string", "${REDIS_URL:redis://localhost:6379}"))
                        .put("kafka", new JsonObject()
                                .put("bootstrap-servers", "${KAFKA_BOOTSTRAP_SERVERS:localhost:9092}"))
                        .put("admin", new JsonObject()
                                .put("cors", new JsonObject()
                                        .put("allowed-origins", "${ADMIN_CORS_ALLOWED_ORIGINS:}"))
                                .put("auth", new JsonObject()
                                        .put("api-key", "${ADMIN_API_KEY:}"))));

        String envKey = "env-admin-key-0123456789abcdef012345";
        Map<String, String> env = Map.of(
                "REDIS_URL", "rediss://:s3cr3t@redis.internal:6380",
                "KAFKA_BOOTSTRAP_SERVERS", "kafka-1.internal:9092,kafka-2.internal:9092",
                "ADMIN_API_KEY", envKey,
                "ADMIN_CORS_ALLOWED_ORIGINS", "https://admin.example.com, https://ops.example.com"
        );

        AppConfig config = new AppConfig(raw, env::get);

        assertEquals("rediss://:s3cr3t@redis.internal:6380", config.getRedisConnectionString());
        assertEquals("kafka-1.internal:9092,kafka-2.internal:9092", config.getKafkaBootstrapServers());
        assertEquals(envKey, config.getAdminApiKey());
        assertEquals(List.of("https://admin.example.com", "https://ops.example.com"),
                config.getAdminCorsAllowedOrigins());
    }

    @Test
    void resolvesCorsOriginsFromAdminCorsOriginsFallbackEnvVar() {
        JsonObject raw = minimalSecureConfig(VALID_TEST_KEY);
        Map<String, String> env = Map.of("ADMIN_CORS_ORIGINS", "https://console.example.com, https://ops.example.com");

        AppConfig config = new AppConfig(raw, env::get);

        assertEquals(List.of("https://console.example.com", "https://ops.example.com"),
                config.getAdminCorsAllowedOrigins());
    }

    @Test
    void rejectsWildcardCorsOrigin() {
        JsonObject raw = minimalSecureConfig(VALID_TEST_KEY);
        raw.getJsonObject("dynamq").getJsonObject("admin")
                .put("cors", new JsonObject().put("allowed-origins", "*"));

        IllegalStateException ex = assertThrows(
                IllegalStateException.class,
                () -> new AppConfig(raw, k -> null));
        assertTrue(ex.getMessage().contains("Wildcard"));
    }

    @Test
    void resolvesCorsAllowedOriginsFromJsonArrayWithEnvVars() {
        JsonObject raw = minimalSecureConfig(VALID_TEST_KEY);
        raw.getJsonObject("dynamq").getJsonObject("admin")
                .put("cors", new JsonObject()
                        .put("allowed-origins", new JsonArray()
                                .add("${PRIMARY_ORIGIN:https://default.local}")
                                .add("https://static.example.com")));

        Map<String, String> env = Map.of("PRIMARY_ORIGIN", "https://prod.example.com");
        AppConfig config = new AppConfig(raw, env::get);

        assertEquals(List.of("https://prod.example.com", "https://static.example.com"),
                config.getAdminCorsAllowedOrigins());
    }

    @Test
    void failsStartupWhenAdminAuthEnabledWithEmptyApiKey() {
        IllegalStateException ex = assertThrows(
                IllegalStateException.class,
                () -> new AppConfig(new JsonObject(), k -> null));
        assertTrue(ex.getMessage().contains("ADMIN_API_KEY"));
    }

    @Test
    void failsStartupWhenAdminApiKeyIsShorterThan32CharactersWithoutEchoingSecret() {
        String shortSecret = "too-short-secret-key-31-chars!!";
        assertEquals(31, shortSecret.length());
        IllegalStateException ex = assertThrows(
                IllegalStateException.class,
                () -> new AppConfig(minimalSecureConfig(shortSecret), k -> null));
        assertTrue(ex.getMessage().contains("32"));
        assertFalse(ex.getMessage().contains(shortSecret));

        String whitespacePaddedShort = "   short-secret   " + " ".repeat(25);
        assertThrows(IllegalStateException.class,
                () -> new AppConfig(minimalSecureConfig(whitespacePaddedShort), k -> null));

        String exact32 = "a".repeat(32);
        AppConfig valid = new AppConfig(minimalSecureConfig(exact32), k -> null);
        assertEquals(exact32, valid.getAdminApiKey());
    }

    @Test
    void failsStartupWhenAdminAuthEnabledWithEmptyApiKeyEvenIfInsecureDefaultsOptInSet() {
        JsonObject raw = new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("security", new JsonObject()
                                .put("allow-insecure-defaults", true))
                        .put("admin", new JsonObject()
                                .put("auth", new JsonObject()
                                        .put("enabled", true)
                                        .put("api-key", ""))));

        assertThrows(IllegalStateException.class, () -> new AppConfig(raw, k -> null));
    }

    @Test
    void failsStartupWhenMqttAuthDisabledWithoutOptIn() {
        JsonObject raw = minimalSecureConfig(VALID_TEST_KEY);
        raw.getJsonObject("dynamq").put("auth", new JsonObject().put("enabled", false));

        IllegalStateException ex = assertThrows(
                IllegalStateException.class,
                () -> new AppConfig(raw, k -> null));
        assertTrue(ex.getMessage().contains("allow-insecure-defaults"));
    }

    @Test
    void failsStartupWhenAclDisabledWithoutOptIn() {
        JsonObject raw = minimalSecureConfig(VALID_TEST_KEY);
        raw.getJsonObject("dynamq").put("acl", new JsonObject().put("enabled", false));

        IllegalStateException ex = assertThrows(
                IllegalStateException.class,
                () -> new AppConfig(raw, k -> null));
        assertTrue(ex.getMessage().contains("allow-insecure-defaults"));
    }

    @Test
    void failsStartupWhenAdminAuthDisabledWithoutOptIn() {
        JsonObject raw = new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("admin", new JsonObject()
                                .put("auth", new JsonObject().put("enabled", false))));

        IllegalStateException ex = assertThrows(
                IllegalStateException.class,
                () -> new AppConfig(raw, k -> null));
        assertTrue(ex.getMessage().contains("allow-insecure-defaults"));
    }

    @Test
    void allowsInsecureDefaultsWhenExplicitlyOptedIn() {
        JsonObject raw = new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("security", new JsonObject()
                                .put("allow-insecure-defaults", true))
                        .put("auth", new JsonObject().put("enabled", false))
                        .put("acl", new JsonObject().put("enabled", false))
                        .put("admin", new JsonObject()
                                .put("auth", new JsonObject().put("enabled", false))));

        AppConfig config = new AppConfig(raw, k -> null);

        assertTrue(config.isAllowInsecureDefaults());
        assertFalse(config.isAuthEnabled());
        assertFalse(config.isAclEnabled());
        assertFalse(config.isAdminAuthEnabled());
    }

    @Test
    void applicationYamlUsesSafeDefaultsAndRequiresAdminApiKey(Vertx vertx, VertxTestContext testContext) {
        ConfigStoreOptions yamlStore = new ConfigStoreOptions()
                .setType("file")
                .setFormat("yaml")
                .setConfig(new JsonObject().put("path", "application.yml"));

        ConfigRetriever retriever = ConfigRetriever.create(vertx, new ConfigRetrieverOptions().addStore(yamlStore));
        retriever.getConfig().onComplete(testContext.succeeding(json -> testContext.verify(() -> {
            // Without ADMIN_API_KEY, startup must fail closed
            assertThrows(IllegalStateException.class, () -> new AppConfig(json, k -> null));

            // With ADMIN_API_KEY provided (32+ chars), startup succeeds with safe localhost defaults
            String runtimeKey = "test-runtime-key-0123456789abcdef012";
            Map<String, String> env = Map.of("ADMIN_API_KEY", runtimeKey);
            AppConfig config = new AppConfig(json, env::get);

            assertTrue(config.isAuthEnabled());
            assertTrue(config.isAclEnabled());
            assertFalse(config.isAclDefaultAllow());
            assertTrue(config.isAdminAuthEnabled());
            assertEquals(runtimeKey, config.getAdminApiKey());
            assertEquals("redis://localhost:6379", config.getRedisConnectionString());
            assertEquals("localhost:9092", config.getKafkaBootstrapServers());
            assertTrue(config.getAdminCorsAllowedOrigins().isEmpty());
            testContext.completeNow();
        })));
    }

    @Test
    void resolvesNodeNameWithPrecedenceOverHostname() {
        JsonObject raw = minimalSecureConfig(VALID_TEST_KEY);
        raw.getJsonObject("dynamq")
                .put("cluster", new JsonObject()
                        .put("enabled", true)
                        .put("node-name", "${HOSTNAME:node-1}"));

        AppConfig withHostnameOnly = new AppConfig(raw, Map.of("HOSTNAME", "host-a")::get);
        assertEquals("host-a", withHostnameOnly.getNodeName());

        AppConfig withNodeName = new AppConfig(raw, Map.of(
                "HOSTNAME", "host-a",
                "NODE_NAME", "dynamq-2")::get);
        assertEquals("dynamq-2", withNodeName.getNodeName());

        AppConfig withFallback = new AppConfig(raw, key -> null);
        assertEquals("node-1", withFallback.getNodeName());
    }

    @Test
    void resolvesMqttAndAdminPortEnvVarsWithSafeFallback() {
        JsonObject raw = minimalSecureConfig(VALID_TEST_KEY);
        raw.getJsonObject("dynamq")
                .put("server", new JsonObject().put("port", 1884));
        raw.getJsonObject("dynamq").getJsonObject("admin")
                .put("port", 8081);

        AppConfig overridden = new AppConfig(raw, Map.of(
                "MQTT_PORT", "2883",
                "ADMIN_PORT", "9080")::get);
        assertEquals(2883, overridden.getServerPort());
        assertEquals(9080, overridden.getAdminPort());

        AppConfig invalidEnv = new AppConfig(raw, Map.of(
                "MQTT_PORT", "not-a-port",
                "ADMIN_PORT", "70000")::get);
        assertEquals(1884, invalidEnv.getServerPort());
        assertEquals(8081, invalidEnv.getAdminPort());
    }

    @Test
    void resolvesRedisHostAndPortPreservingCredentials() {
        JsonObject raw = minimalSecureConfig(VALID_TEST_KEY);
        raw.getJsonObject("dynamq")
                .put("redis", new JsonObject()
                        .put("enabled", true)
                        .put("connection-string", "redis://:secret@host.docker.internal:6379/2"));

        AppConfig hostOnly = new AppConfig(raw, Map.of("REDIS_HOST", "redis-cluster")::get);
        assertEquals("redis://:secret@redis-cluster:6379/2", hostOnly.getRedisConnectionString());

        AppConfig portOnly = new AppConfig(raw, Map.of("REDIS_PORT", "6380")::get);
        assertEquals("redis://:secret@host.docker.internal:6380/2", portOnly.getRedisConnectionString());

        AppConfig both = new AppConfig(raw, Map.of(
                "REDIS_HOST", "10.0.0.5",
                "REDIS_PORT", "6381")::get);
        assertEquals("redis://:secret@10.0.0.5:6381/2", both.getRedisConnectionString());

        AppConfig invalidPort = new AppConfig(raw, Map.of(
                "REDIS_HOST", "redis",
                "REDIS_PORT", "bad")::get);
        assertEquals("redis://:secret@redis:6379/2", invalidPort.getRedisConnectionString());
    }

    @Test
    void resolvesPlaceholderVariablesForAdminApiKeyAndSsl() {
        JsonObject raw = new JsonObject().put("dynamq", new JsonObject()
                .put("ssl", new JsonObject()
                        .put("enabled", true)
                        .put("cert-path", "${SSL_CERT_PATH:certs/server.crt}")
                        .put("key-path", "${SSL_KEY_PATH:certs/server.key}")
                        .put("key-password", "${SSL_KEY_PASSWORD:}"))
                .put("admin", new JsonObject()
                        .put("auth", new JsonObject()
                                .put("enabled", true)
                                .put("api-key", "${ADMIN_API_KEY:default-key}"))));

        String prodSecret = "prod-secret-key-0123456789abcdef0123";
        AppConfig config = new AppConfig(raw, Map.of(
                "SSL_CERT_PATH", "/etc/certs/tls.crt",
                "ADMIN_API_KEY", prodSecret)::get);

        assertTrue(config.isSslEnabled());
        assertEquals("/etc/certs/tls.crt", config.getSslCertPath());
        assertEquals("certs/server.key", config.getSslKeyPath());
        assertEquals("", config.getSslKeyPassword());
        assertTrue(config.isAdminAuthEnabled());
        assertEquals(prodSecret, config.getAdminApiKey());
    }

    @Test
    void resolvesAuthAndAclProvidersFromEnvironmentWithSimpleFallback() {
        JsonObject raw = minimalSecureConfig(VALID_TEST_KEY);
        raw.getJsonObject("dynamq")
                .put("auth", new JsonObject()
                        .put("enabled", true)
                        .put("provider", "${MQTT_AUTH_PROVIDER:simple}"))
                .put("acl", new JsonObject()
                        .put("enabled", true)
                        .put("provider", "${MQTT_ACL_PROVIDER:simple}"));

        AppConfig defaults = new AppConfig(raw, k -> null);
        assertEquals("simple", defaults.getAuthProvider());
        assertEquals("simple", defaults.getAclProvider());

        AppConfig redisBacked = new AppConfig(raw, Map.of(
                "MQTT_AUTH_PROVIDER", "redis",
                "MQTT_ACL_PROVIDER", "redis")::get);
        assertEquals("redis", redisBacked.getAuthProvider());
        assertEquals("redis", redisBacked.getAclProvider());

        AppConfig blankEnv = new AppConfig(raw, Map.of(
                "MQTT_AUTH_PROVIDER", "   ",
                "MQTT_ACL_PROVIDER", "")::get);
        assertEquals("simple", blankEnv.getAuthProvider());
        assertEquals("simple", blankEnv.getAclProvider());
    }

    @Test
    void parsesScopedAdminRbacKeysAndAuditMaxEntries() {
        JsonObject raw = new JsonObject().put("dynamq", new JsonObject()
                .put("admin", new JsonObject()
                        .put("audit", new JsonObject().put("max-entries", 250))
                        .put("auth", new JsonObject()
                                .put("enabled", true)
                                .put("api-key", "")
                                .put("keys", new JsonArray()
                                        .add(new JsonObject()
                                                .put("name", "ops-admin")
                                                .put("key", "${PRIMARY_ADMIN_KEY:}")
                                                .put("role", "ADMIN"))
                                        .add(new JsonObject()
                                                .put("name", "readonly-viewer")
                                                .put("key", "${VIEWER_KEY:}")
                                                .put("role", "viewer"))
                                        .add(new JsonObject()
                                                .put("name", "unset-optional")
                                                .put("key", "${OPTIONAL_KEY:}")
                                                .put("role", "VIEWER"))))));

        String primaryAdminKey = "super-secret-admin-key-0123456789abc";
        String viewerKey = "super-secret-viewer-key-0123456789ab";
        AppConfig config = new AppConfig(raw, Map.of(
                "PRIMARY_ADMIN_KEY", primaryAdminKey,
                "VIEWER_KEY", viewerKey)::get);

        assertEquals(250, config.getAdminAuditMaxEntries());
        assertEquals(2, config.getAdminApiKeys().size());
        assertEquals("ops-admin", config.getAdminApiKeys().get(0).name());
        assertEquals(AdminRole.ADMIN, config.getAdminApiKeys().get(0).role());
        assertEquals("readonly-viewer", config.getAdminApiKeys().get(1).name());
        assertEquals(AdminRole.VIEWER, config.getAdminApiKeys().get(1).role());
        assertFalse(config.getAdminApiKeys().get(0).toString().contains(primaryAdminKey));
    }

    @Test
    void rejectsScopedAdminKeyShorterThan32CharactersWithoutEchoingSecret() {
        String shortScopedKey = "short-scoped-key-only-31-chars!";
        assertEquals(31, shortScopedKey.length());
        JsonObject raw = new JsonObject().put("dynamq", new JsonObject()
                .put("admin", new JsonObject()
                        .put("auth", new JsonObject()
                                .put("enabled", true)
                                .put("keys", new JsonArray()
                                        .add(new JsonObject()
                                                .put("name", "weak-viewer")
                                                .put("key", shortScopedKey)
                                                .put("role", "VIEWER"))))));

        IllegalStateException ex = assertThrows(IllegalStateException.class, () -> new AppConfig(raw, k -> null));
        assertTrue(ex.getMessage().contains("32"));
        assertTrue(ex.getMessage().contains("weak-viewer"));
        assertFalse(ex.getMessage().contains(shortScopedKey));
    }

    @Test
    void rejectsInvalidAdminRoleInScopedKeys() {
        JsonObject raw = new JsonObject().put("dynamq", new JsonObject()
                .put("admin", new JsonObject()
                        .put("auth", new JsonObject()
                                .put("enabled", true)
                                .put("keys", new JsonArray()
                                        .add(new JsonObject()
                                                .put("name", "bad-role")
                                                .put("key", "some-key")
                                                .put("role", "SUPERUSER"))))));

        IllegalStateException ex = assertThrows(IllegalStateException.class, () -> new AppConfig(raw, k -> null));
        assertTrue(ex.getMessage().contains("Invalid role"));
    }

    @Test
    void loadsShutdownAndDrainTimeoutsWithSafeDefaultsAndNonNegativeBounds() {
        AppConfig defaults = new AppConfig(minimalSecureConfig(VALID_TEST_KEY), k -> null);

        assertTrue(defaults.getReadinessDrainDelayMs() > 0);
        assertTrue(defaults.getDrainTimeoutMs() > 0);
        assertTrue(defaults.getShutdownTimeoutMs() > defaults.getReadinessDrainDelayMs() + defaults.getDrainTimeoutMs(),
                "Default shutdown-timeout-ms must exceed readiness-drain-delay-ms + drain-timeout-ms");

        JsonObject customRaw = minimalSecureConfig(VALID_TEST_KEY);
        customRaw.getJsonObject("dynamq").put("server", new JsonObject()
                .put("readiness-drain-delay-ms", 2500L)
                .put("drain-timeout-ms", 7500L)
                .put("shutdown-timeout-ms", 15000L));
        AppConfig custom = new AppConfig(customRaw, k -> null);
        assertEquals(2500L, custom.getReadinessDrainDelayMs());
        assertEquals(7500L, custom.getDrainTimeoutMs());
        assertEquals(15000L, custom.getShutdownTimeoutMs());

        JsonObject zeroAndNegativeRaw = minimalSecureConfig(VALID_TEST_KEY);
        zeroAndNegativeRaw.getJsonObject("dynamq").put("server", new JsonObject()
                .put("readiness-drain-delay-ms", 0L)
                .put("drain-timeout-ms", -100L)
                .put("shutdown-timeout-ms", -500L));
        AppConfig clamped = new AppConfig(zeroAndNegativeRaw, k -> null);
        assertEquals(0L, clamped.getReadinessDrainDelayMs());
        assertEquals(0L, clamped.getDrainTimeoutMs());
        assertEquals(0L, clamped.getShutdownTimeoutMs());
    }

    @Test
    void loadsDefaultsAndOverridesForTlsReloadThrottlingLockoutAndPasswordPolicy() {
        AppConfig defaults = new AppConfig(minimalSecureConfig(VALID_TEST_KEY), k -> null);
        assertTrue(defaults.isSslReloadEnabled());
        assertEquals(30000L, defaults.getSslReloadPollIntervalMs());
        assertEquals(1000L, defaults.getSslReloadDebounceMs());
        assertEquals(12, defaults.getPasswordMinLength());
        assertEquals(128, defaults.getPasswordMaxLength());
        assertTrue(defaults.isPasswordRequireUppercase());
        assertTrue(defaults.isPasswordRequireLowercase());
        assertTrue(defaults.isPasswordRequireDigit());
        assertTrue(defaults.isPasswordRequireSpecial());
        assertTrue(defaults.isAdminHttpRateLimitEnabled());
        assertEquals(120, defaults.getAdminHttpRateLimitMaxRequests());
        assertEquals(60, defaults.getAdminHttpRateLimitWindowSeconds());
        assertEquals(10000, defaults.getAdminHttpRateLimitMaxTrackedIps());
        assertTrue(defaults.isAdminAuthLockoutEnabled());
        assertEquals(5, defaults.getAdminAuthLockoutMaxFailures());
        assertEquals(300, defaults.getAdminAuthLockoutFailureWindowSeconds());
        assertEquals(300, defaults.getAdminAuthLockoutDurationSeconds());
        assertEquals(3600, defaults.getAdminAuthLockoutMaxDurationSeconds());
        assertEquals(10000, defaults.getAdminAuthLockoutMaxTrackedIps());

        JsonObject customRaw = new JsonObject().put("dynamq", new JsonObject()
                .put("ssl", new JsonObject()
                        .put("reload", new JsonObject()
                                .put("enabled", false)
                                .put("poll-interval-ms", 5000L)
                                .put("debounce-ms", 250L)))
                .put("auth", new JsonObject()
                        .put("password-policy", new JsonObject()
                                .put("min-length", 16)
                                .put("max-length", 64)
                                .put("require-uppercase", true)
                                .put("require-lowercase", true)
                                .put("require-digit", true)
                                .put("require-special", false)))
                .put("admin", new JsonObject()
                        .put("rate-limit", new JsonObject()
                                .put("trusted-proxies", new JsonArray().add("10.0.0.1")))
                        .put("http-rate-limit", new JsonObject()
                                .put("enabled", true)
                                .put("max-requests", 30)
                                .put("window-seconds", 10)
                                .put("max-tracked-ips", 500))
                        .put("auth", new JsonObject()
                                .put("enabled", true)
                                .put("api-key", VALID_TEST_KEY)
                                .put("lockout", new JsonObject()
                                        .put("enabled", true)
                                        .put("max-failures", 3)
                                        .put("failure-window-seconds", 120)
                                        .put("lockout-duration-seconds", 60)
                                        .put("max-lockout-duration-seconds", 600)
                                        .put("max-tracked-ips", 200)))));

        AppConfig custom = new AppConfig(customRaw, k -> null);
        assertFalse(custom.isSslReloadEnabled());
        assertEquals(5000L, custom.getSslReloadPollIntervalMs());
        assertEquals(250L, custom.getSslReloadDebounceMs());
        assertEquals(16, custom.getPasswordMinLength());
        assertEquals(64, custom.getPasswordMaxLength());
        assertFalse(custom.isPasswordRequireSpecial());
        assertEquals(30, custom.getAdminHttpRateLimitMaxRequests());
        assertEquals(10, custom.getAdminHttpRateLimitWindowSeconds());
        assertEquals(500, custom.getAdminHttpRateLimitMaxTrackedIps());
        // Falls back to dynamq.admin.rate-limit.trusted-proxies when not explicitly set on http-rate-limit
        assertEquals(List.of("10.0.0.1"), custom.getAdminHttpRateLimitTrustedProxies());
        assertEquals(3, custom.getAdminAuthLockoutMaxFailures());
        assertEquals(120, custom.getAdminAuthLockoutFailureWindowSeconds());
        assertEquals(60, custom.getAdminAuthLockoutDurationSeconds());
        assertEquals(600, custom.getAdminAuthLockoutMaxDurationSeconds());
        assertEquals(200, custom.getAdminAuthLockoutMaxTrackedIps());
    }
}
