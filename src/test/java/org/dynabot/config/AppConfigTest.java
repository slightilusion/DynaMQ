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

    private JsonObject minimalSecureConfig(String apiKey) {
        return new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("admin", new JsonObject()
                                .put("auth", new JsonObject()
                                        .put("api-key", apiKey))));
    }

    @Test
    void enforcesFailClosedDefaultsWhenMinimalConfigProvided() {
        AppConfig config = new AppConfig(minimalSecureConfig("strong-secret-key"), k -> null);

        assertTrue(config.isAuthEnabled());
        assertTrue(config.isAclEnabled());
        assertFalse(config.isAclDefaultAllow());
        assertTrue(config.isAdminAuthEnabled());
        assertFalse(config.isAllowInsecureDefaults());
        assertEquals("strong-secret-key", config.getAdminApiKey());
        assertEquals("redis://localhost:6379", config.getRedisConnectionString());
        assertEquals("localhost:9092", config.getKafkaBootstrapServers());
        assertTrue(config.getAdminCorsAllowedOrigins().isEmpty());
        assertEquals(1024L * 1024L, config.getAdminMaxBodySize());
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

        Map<String, String> env = Map.of(
                "REDIS_URL", "rediss://:s3cr3t@redis.internal:6380",
                "KAFKA_BOOTSTRAP_SERVERS", "kafka-1.internal:9092,kafka-2.internal:9092",
                "ADMIN_API_KEY", "env-admin-key",
                "ADMIN_CORS_ALLOWED_ORIGINS", "https://admin.example.com, https://ops.example.com"
        );

        AppConfig config = new AppConfig(raw, env::get);

        assertEquals("rediss://:s3cr3t@redis.internal:6380", config.getRedisConnectionString());
        assertEquals("kafka-1.internal:9092,kafka-2.internal:9092", config.getKafkaBootstrapServers());
        assertEquals("env-admin-key", config.getAdminApiKey());
        assertEquals(List.of("https://admin.example.com", "https://ops.example.com"),
                config.getAdminCorsAllowedOrigins());
    }

    @Test
    void resolvesCorsAllowedOriginsFromJsonArrayWithEnvVars() {
        JsonObject raw = minimalSecureConfig("secret");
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
        JsonObject raw = minimalSecureConfig("secret");
        raw.getJsonObject("dynamq").put("auth", new JsonObject().put("enabled", false));

        IllegalStateException ex = assertThrows(
                IllegalStateException.class,
                () -> new AppConfig(raw, k -> null));
        assertTrue(ex.getMessage().contains("allow-insecure-defaults"));
    }

    @Test
    void failsStartupWhenAclDisabledWithoutOptIn() {
        JsonObject raw = minimalSecureConfig("secret");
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

            // With ADMIN_API_KEY provided, startup succeeds with safe localhost defaults
            Map<String, String> env = Map.of("ADMIN_API_KEY", "test-runtime-key");
            AppConfig config = new AppConfig(json, env::get);

            assertTrue(config.isAuthEnabled());
            assertTrue(config.isAclEnabled());
            assertFalse(config.isAclDefaultAllow());
            assertTrue(config.isAdminAuthEnabled());
            assertEquals("test-runtime-key", config.getAdminApiKey());
            assertEquals("redis://localhost:6379", config.getRedisConnectionString());
            assertEquals("localhost:9092", config.getKafkaBootstrapServers());
            assertTrue(config.getAdminCorsAllowedOrigins().isEmpty());
            testContext.completeNow();
        })));
    }
}
