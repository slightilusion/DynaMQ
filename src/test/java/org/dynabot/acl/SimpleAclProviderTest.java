package org.dynabot.acl;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.dynabot.config.AppConfig;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SimpleAclProviderTest {

    @Test
    void enforcesRulePriorityAndDefaultPolicy() {
        JsonObject raw = new JsonObject().put("dynamq", new JsonObject()
                .put("acl", new JsonObject()
                        .put("enabled", true)
                        .put("default-allow", false)
                        .put("rules", new JsonArray()
                                .add(new JsonObject()
                                        .put("id", "allow-all-sensors")
                                        .put("clientId", "*")
                                        .put("username", "*")
                                        .put("action", "publish")
                                        .put("topic", "sensors/#")
                                        .put("allow", true)
                                        .put("priority", 10))
                                .add(new JsonObject()
                                        .put("id", "deny-secret-sensor")
                                        .put("clientId", "guest-*")
                                        .put("username", "*")
                                        .put("action", "publish")
                                        .put("topic", "sensors/secret/#")
                                        .put("allow", false)
                                        .put("priority", 100)))));

        SimpleAclProvider provider = new SimpleAclProvider(new AppConfig(org.dynabot.TestConfigs.withTestSecurity(raw)));

        assertTrue(provider.checkPermission("sensor-1", "user1", AclProvider.ACTION_PUBLISH, "sensors/temp").result());
        assertFalse(provider.checkPermission("guest-1", "user1", AclProvider.ACTION_PUBLISH, "sensors/secret/key").result());
        assertFalse(provider.checkPermission("sensor-1", "user1", AclProvider.ACTION_SUBSCRIBE, "admin/commands").result());
    }

    @Test
    void supportsDynamicAddRemoveAndReload() {
        JsonObject raw = new JsonObject().put("dynamq", new JsonObject()
                .put("acl", new JsonObject()
                        .put("enabled", true)
                        .put("default-allow", true)));

        SimpleAclProvider provider = new SimpleAclProvider(new AppConfig(org.dynabot.TestConfigs.withTestSecurity(raw)));
        assertTrue(provider.checkPermission("c1", "u1", AclProvider.ACTION_PUBLISH, "private/data").result());

        AclRule denyRule = AclRule.builder()
                .id("deny-private")
                .clientIdPattern("*")
                .usernamePattern("*")
                .action(AclProvider.ACTION_PUBLISH)
                .topicPattern("private/#")
                .allow(false)
                .priority(50)
                .build();

        provider.addRule(denyRule);
        assertFalse(provider.checkPermission("c1", "u1", AclProvider.ACTION_PUBLISH, "private/data").result());

        provider.removeRule("deny-private");
        assertTrue(provider.checkPermission("c1", "u1", AclProvider.ACTION_PUBLISH, "private/data").result());
        assertTrue(provider.reload().succeeded());
    }
}
