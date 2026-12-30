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
}
