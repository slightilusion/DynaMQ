package org.dynabot.auth;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.dynabot.config.AppConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SimpleAuthProviderTest {

    private SimpleAuthProvider authProvider;

    @BeforeEach
    void setUp() {
        PasswordHasher hasher = new PasswordHasher(4);
        JsonObject raw = new JsonObject().put("dynamq", new JsonObject()
                .put("auth", new JsonObject()
                        .put("enabled", true)
                        .put("provider", "simple")
                        .put("bcrypt-cost", 4)
                        .put("simple", new JsonObject()
                                .put("users", new JsonArray()
                                        .add(new JsonObject().put("username", "alice").put("password-hash", hasher.hash("secret123")))
                                        .add(new JsonObject().put("username", "device1").put("password-hash", hasher.hash("tok-999")))))));
        authProvider = new SimpleAuthProvider(new AppConfig(org.dynabot.TestConfigs.withTestSecurity(raw)));
    }

    @Test
    void authenticatesValidCredentials() {
        AuthResult result = authProvider.authenticate("client-1", "alice", "secret123").result();
        assertTrue(result.isSuccess());
        assertEquals("alice", result.getPrincipal());
    }

    @Test
    void rejectsWrongPasswordUnknownUserAndMissingCredentials() {
        AuthResult wrongPass = authProvider.authenticate("client-1", "alice", "wrong").result();
        assertFalse(wrongPass.isSuccess());
        assertEquals("Invalid password", wrongPass.getErrorMessage());

        AuthResult unknownUser = authProvider.authenticate("client-1", "bob", "secret123").result();
        assertFalse(unknownUser.isSuccess());
        assertEquals("Unknown user", unknownUser.getErrorMessage());

        AuthResult nullUser = authProvider.authenticate("client-1", null, "secret123").result();
        assertFalse(nullUser.isSuccess());

        AuthResult nullPass = authProvider.authenticate("client-1", "alice", null).result();
        assertFalse(nullPass.isSuccess());
    }

    @Test
    void authorizesAuthenticatedClients() {
        assertTrue(authProvider.authorize("client-1", "publish", "sensors/temp").result());
    }

    @Test
    void rejectsEmptyUserListWhenAuthEnabled() {
        JsonObject raw = new JsonObject().put("dynamq", new JsonObject()
                .put("auth", new JsonObject()
                        .put("enabled", true)
                        .put("provider", "simple")
                        .put("bcrypt-cost", 4)
                        .put("simple", new JsonObject()
                                .put("users", new JsonArray()))));

        AppConfig config = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(raw), k -> null);
        IllegalStateException ex = assertThrows(IllegalStateException.class, () -> new SimpleAuthProvider(config));
        assertTrue(ex.getMessage().contains("no valid users are configured"));
    }

    @Test
    void rejectsStartupWhenAllConfiguredPasswordsAreDisallowedPlaintext() {
        JsonObject raw = new JsonObject().put("dynamq", new JsonObject()
                .put("auth", new JsonObject()
                        .put("enabled", true)
                        .put("provider", "simple")
                        .put("allow-legacy-plaintext", false)
                        .put("bcrypt-cost", 4)
                        .put("simple", new JsonObject()
                                .put("users", new JsonArray()
                                        .add(new JsonObject().put("username", "alice").put("password", "plaintext"))))));

        AppConfig config = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(raw), k -> null);
        assertThrows(IllegalStateException.class, () -> new SimpleAuthProvider(config));
    }

    @Test
    void loadsCredentialsFromEnvironmentVariablesAndPlaceholders() {
        PasswordHasher hasher = new PasswordHasher(4);
        String envUserHash = hasher.hash("env-pass-1");
        String listUserHash = hasher.hash("env-pass-2");
        String placeholderHash = hasher.hash("placeholder-pass");

        JsonObject raw = new JsonObject().put("dynamq", new JsonObject()
                .put("auth", new JsonObject()
                        .put("enabled", true)
                        .put("provider", "simple")
                        .put("bcrypt-cost", 4)
                        .put("simple", new JsonObject()
                                .put("users", new JsonArray()
                                        .add(new JsonObject()
                                                .put("username", "${PLACEHOLDER_USER:}")
                                                .put("password-hash", "${PLACEHOLDER_HASH:}"))))));

        java.util.Map<String, String> env = java.util.Map.of(
                "MQTT_AUTH_USERNAME", "env-single",
                "MQTT_AUTH_PASSWORD_HASH", envUserHash,
                "MQTT_AUTH_USERS", "env-multi:" + listUserHash + ", malformed-entry",
                "PLACEHOLDER_USER", "yaml-env-user",
                "PLACEHOLDER_HASH", placeholderHash
        );

        AppConfig config = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(raw), env::get);
        SimpleAuthProvider provider = new SimpleAuthProvider(config);

        assertTrue(provider.authenticate("c1", "env-single", "env-pass-1").result().isSuccess());
        assertFalse(provider.authenticate("c1", "env-single", "wrong").result().isSuccess());
        assertTrue(provider.authenticate("c2", "env-multi", "env-pass-2").result().isSuccess());
        assertTrue(provider.authenticate("c3", "yaml-env-user", "placeholder-pass").result().isSuccess());
    }
}
