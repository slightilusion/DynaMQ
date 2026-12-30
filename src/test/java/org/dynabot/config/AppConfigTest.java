package org.dynabot.config;

import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class AppConfigTest {

    @Test
    void loadsDefaultsWhenConfigIsEmpty() {
        AppConfig config = new AppConfig(new JsonObject(), key -> null);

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
        assertFalse(config.isAdminAuthEnabled());
        assertEquals("dynamq-admin-secret-key", config.getAdminApiKey());
        assertEquals(9090, config.getMetricsPort());
        assertEquals("/metrics", config.getMetricsPath());
    }

    @Test
    void resolvesNodeNameWithPrecedenceOverHostname() {
        JsonObject raw = new JsonObject().put("dynamq", new JsonObject()
                .put("cluster", new JsonObject()
                        .put("enabled", true)
                        .put("node-name", "${HOSTNAME:node-1}")));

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
        JsonObject raw = new JsonObject().put("dynamq", new JsonObject()
                .put("server", new JsonObject().put("port", 1884))
                .put("admin", new JsonObject().put("port", 8081)));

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
        JsonObject raw = new JsonObject().put("dynamq", new JsonObject()
                .put("redis", new JsonObject()
                        .put("enabled", true)
                        .put("connection-string", "redis://:secret@host.docker.internal:6379/2")));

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

        AppConfig config = new AppConfig(raw, Map.of(
                "SSL_CERT_PATH", "/etc/certs/tls.crt",
                "ADMIN_API_KEY", "prod-secret")::get);

        assertTrue(config.isSslEnabled());
        assertEquals("/etc/certs/tls.crt", config.getSslCertPath());
        assertEquals("certs/server.key", config.getSslKeyPath());
        assertEquals("", config.getSslKeyPassword());
        assertTrue(config.isAdminAuthEnabled());
        assertEquals("prod-secret", config.getAdminApiKey());
    }
}
