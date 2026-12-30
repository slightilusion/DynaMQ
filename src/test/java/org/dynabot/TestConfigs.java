package org.dynabot;

import io.vertx.core.json.JsonObject;

/**
 * Test helper that supplies explicit test-only security defaults (admin API key and
 * opt-in for disabling auth/ACL in isolated unit tests) without altering any config
 * fields explicitly set by the test.
 */
public final class TestConfigs {

    private TestConfigs() {
    }

    public static JsonObject withTestSecurity(JsonObject root) {
        JsonObject safeRoot = root != null ? root.copy() : new JsonObject();
        JsonObject dynamq = safeRoot.getJsonObject("dynamq");
        if (dynamq == null) {
            dynamq = new JsonObject();
            safeRoot.put("dynamq", dynamq);
        }

        JsonObject security = dynamq.getJsonObject("security");
        if (security == null) {
            security = new JsonObject();
            dynamq.put("security", security);
        }
        if (!security.containsKey("allow-insecure-defaults")) {
            security.put("allow-insecure-defaults", true);
        }

        JsonObject admin = dynamq.getJsonObject("admin");
        if (admin == null) {
            admin = new JsonObject();
            dynamq.put("admin", admin);
        }
        JsonObject adminAuth = admin.getJsonObject("auth");
        if (adminAuth == null) {
            adminAuth = new JsonObject();
            admin.put("auth", adminAuth);
        }
        if (!adminAuth.containsKey("api-key")) {
            adminAuth.put("api-key", "test-api-key-0123456789abcdef01234567");
        }
        return safeRoot;
    }
}
