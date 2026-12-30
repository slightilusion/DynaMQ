package org.dynabot.auth;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import lombok.extern.slf4j.Slf4j;
import org.dynabot.config.AppConfig;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/**
 * Simple in-memory auth provider using config file credentials.
 * Stores only BCrypt password hashes in memory and performs verification off the Vert.x event loop.
 */
@Slf4j
public class SimpleAuthProvider implements AuthProvider {

    private final Vertx vertx;
    private final PasswordHasher passwordHasher;
    private final boolean allowLegacyPlaintext;
    private final Map<String, String> users;

    public SimpleAuthProvider(AppConfig config) {
        this(null, config);
    }

    public SimpleAuthProvider(Vertx vertx, AppConfig config) {
        this.vertx = vertx;
        this.passwordHasher = new PasswordHasher(config.getAuthBcryptCost());
        this.allowLegacyPlaintext = config.isAuthAllowLegacyPlaintext();
        this.users = Collections.unmodifiableMap(loadUsers(config));
    }

    private Map<String, String> loadUsers(AppConfig config) {
        Map<String, String> loaded = new HashMap<>();
        JsonObject dynamq = config.getConfig().getJsonObject("dynamq", new JsonObject());
        JsonObject auth = dynamq.getJsonObject("auth", new JsonObject());
        JsonObject simple = auth.getJsonObject("simple", new JsonObject());
        JsonArray usersArray = simple.getJsonArray("users", new JsonArray());

        for (int i = 0; i < usersArray.size(); i++) {
            JsonObject user = usersArray.getJsonObject(i);
            if (user == null) {
                continue;
            }
            String username = config.resolveEnv(user.getString("username"));
            String credential = user.getString("password-hash");
            if (credential == null) {
                credential = user.getString("passwordHash");
            }
            if (credential == null) {
                credential = user.getString("password");
            }
            credential = config.resolveEnv(credential);

            registerUser(loaded, username, credential);
        }

        // Load optional environment-backed credentials (never hardcoded in application.yml)
        String envUsername = config.getEnv("MQTT_AUTH_USERNAME");
        String envPasswordHash = config.getEnv("MQTT_AUTH_PASSWORD_HASH");
        if (envUsername != null && !envUsername.isBlank()
                && envPasswordHash != null && !envPasswordHash.isBlank()) {
            registerUser(loaded, envUsername.trim(), envPasswordHash.trim());
        }

        String envUsers = config.getEnv("MQTT_AUTH_USERS");
        if (envUsers != null && !envUsers.isBlank()) {
            for (String entry : envUsers.split("[,\\r\\n]+")) {
                String trimmed = entry.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                int sep = trimmed.indexOf(':');
                if (sep <= 0 || sep == trimmed.length() - 1) {
                    log.warn("Ignoring malformed MQTT_AUTH_USERS entry (expected 'username:bcrypt_hash')");
                    continue;
                }
                String username = trimmed.substring(0, sep).trim();
                String credential = trimmed.substring(sep + 1).trim();
                registerUser(loaded, username, credential);
            }
        }

        if (config.isAuthEnabled() && loaded.isEmpty()) {
            throw new IllegalStateException(
                    "MQTT authentication is enabled (dynamq.auth.enabled=true) with provider 'simple', "
                            + "but no valid users are configured. Configure BCrypt-hashed users in "
                            + "dynamq.auth.simple.users, set MQTT_AUTH_USERNAME and MQTT_AUTH_PASSWORD_HASH "
                            + "(or MQTT_AUTH_USERS), or set dynamq.auth.provider=redis.");
        }

        log.info("Loaded {} users from configuration (BCrypt-hashed)", loaded.size());
        return loaded;
    }

    private void registerUser(Map<String, String> loaded, String username, String credential) {
        if (username == null || username.isBlank() || credential == null || credential.isBlank()) {
            return;
        }

        if (PasswordHasher.isBcryptHash(credential)) {
            loaded.put(username, credential);
        } else if (allowLegacyPlaintext) {
            log.warn("Migrating legacy plaintext password in config for user '{}' to BCrypt hash in memory. "
                    + "Update configuration to store BCrypt hashes directly.", username);
            loaded.put(username, passwordHasher.hash(credential));
        } else {
            log.error("Refusing to load plaintext password for user '{}' because "
                    + "dynamq.auth.allow-legacy-plaintext is false", username);
        }
    }

    @Override
    public Future<AuthResult> authenticate(String clientId, String username, String password) {
        if (username == null || password == null) {
            log.debug("Authentication failed for client {}: missing credentials", clientId);
            return Future.succeededFuture(AuthResult.failed("Missing username or password"));
        }

        if (vertx != null) {
            return vertx.executeBlocking(() -> verifyCredentials(clientId, username, password), false);
        }
        return Future.succeededFuture(verifyCredentials(clientId, username, password));
    }

    private AuthResult verifyCredentials(String clientId, String username, String password) {
        String storedHash = users.get(username);
        if (storedHash == null) {
            passwordHasher.dummyVerify(password);
            log.debug("Authentication failed for client {}: unknown user {}", clientId, username);
            return AuthResult.failed("Unknown user");
        }

        if (!passwordHasher.verify(password, storedHash)) {
            log.debug("Authentication failed for client {}: wrong password", clientId);
            return AuthResult.failed("Invalid password");
        }

        log.debug("Authentication successful for client {} as user {}", clientId, username);
        return AuthResult.success(username);
    }

    /**
     * Returns the stored BCrypt hash for a username (or null if not loaded).
     */
    public String getStoredHash(String username) {
        return users.get(username);
    }

    @Override
    public Future<Boolean> authorize(String clientId, String action, String topic) {
        // Simple provider allows all actions for authenticated users
        return Future.succeededFuture(true);
    }
}
