package org.dynabot.auth;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.redis.client.Redis;
import io.vertx.redis.client.RedisAPI;
import io.vertx.redis.client.RedisOptions;
import lombok.extern.slf4j.Slf4j;
import org.dynabot.config.AppConfig;

import java.util.List;

/**
 * Redis-based auth provider for distributed authentication.
 * Stores BCrypt password hashes in Redis with format: dynamq:user:{username} -> bcrypt_hash.
 * Hashing and verification execute off the Vert.x event loop.
 */
@Slf4j
public class RedisAuthProvider implements AuthProvider {

    private static final String USER_KEY_PREFIX = "dynamq:user:";

    private final Vertx vertx;
    private final RedisAPI redis;
    private final PasswordHasher passwordHasher;
    private final boolean allowLegacyPlaintext;

    public RedisAuthProvider(Vertx vertx, AppConfig config) {
        this(vertx, createRedisApi(vertx, config), config);
    }

    public RedisAuthProvider(Vertx vertx, RedisAPI redis, AppConfig config) {
        this.vertx = vertx;
        this.redis = redis;
        this.passwordHasher = new PasswordHasher(config.getAuthBcryptCost());
        this.allowLegacyPlaintext = config.isAuthAllowLegacyPlaintext();
        log.info("Redis auth provider initialized (allowLegacyPlaintext={})", allowLegacyPlaintext);
    }

    private static RedisAPI createRedisApi(Vertx vertx, AppConfig config) {
        RedisOptions options = new RedisOptions()
                .setConnectionString(config.getRedisConnectionString())
                .setMaxPoolSize(config.getRedisMaxPoolSize());
        Redis client = Redis.createClient(vertx, options);
        return RedisAPI.api(client);
    }

    private record VerificationOutcome(AuthResult result, String migratedHash) {
    }

    @Override
    public Future<AuthResult> authenticate(String clientId, String username, String password) {
        if (username == null || password == null) {
            return Future.succeededFuture(AuthResult.failed("Missing username or password"));
        }

        String key = USER_KEY_PREFIX + username;

        return redis.get(key)
                .compose(response -> vertx.executeBlocking(() -> {
                    if (response == null) {
                        passwordHasher.dummyVerify(password);
                        log.debug("Authentication failed for {}: user not found", username);
                        return new VerificationOutcome(AuthResult.failed("Unknown user"), null);
                    }

                    String storedCredential = response.toString();
                    if (PasswordHasher.isBcryptHash(storedCredential)) {
                        if (!passwordHasher.verify(password, storedCredential)) {
                            log.debug("Authentication failed for {}: wrong password", username);
                            return new VerificationOutcome(AuthResult.failed("Invalid password"), null);
                        }
                        log.debug("Authentication successful for {} as {}", clientId, username);
                        return new VerificationOutcome(AuthResult.success(username), null);
                    }

                    if (!allowLegacyPlaintext) {
                        log.warn("Rejected non-BCrypt stored credential for user '{}' because "
                                + "dynamq.auth.allow-legacy-plaintext is false", username);
                        return new VerificationOutcome(AuthResult.failed("Invalid password format"), null);
                    }

                    if (!PasswordHasher.constantTimeEquals(storedCredential, password)) {
                        log.debug("Authentication failed for {}: wrong legacy password", username);
                        return new VerificationOutcome(AuthResult.failed("Invalid password"), null);
                    }

                    log.warn("Migrating legacy plaintext credential in Redis for user '{}' to BCrypt hash", username);
                    String migratedHash = passwordHasher.hash(password);
                    return new VerificationOutcome(AuthResult.success(username), migratedHash);
                }, false))
                .compose(outcome -> {
                    if (outcome.migratedHash() != null) {
                        return redis.set(List.of(key, outcome.migratedHash()))
                                .map(v -> outcome.result())
                                .recover(err -> {
                                    log.warn("Failed to persist migrated BCrypt hash for {}: {}",
                                            username, err.getMessage());
                                    return Future.succeededFuture(outcome.result());
                                });
                    }
                    return Future.succeededFuture(outcome.result());
                })
                .otherwise(err -> {
                    log.error("Redis auth error: {}", err.getMessage());
                    return AuthResult.failed("Authentication error");
                });
    }

    @Override
    public Future<Boolean> authorize(String clientId, String action, String topic) {
        // For now, allow all for authenticated users
        // Can be extended to check ACLs in Redis
        return Future.succeededFuture(true);
    }

    /**
     * Add a user (utility method for admin). Always stores a BCrypt hash in Redis.
     */
    public Future<Void> addUser(String username, String password) {
        if (username == null || username.isEmpty() || password == null) {
            return Future.failedFuture(new IllegalArgumentException("Username and password must not be null/empty"));
        }
        String key = USER_KEY_PREFIX + username;
        return vertx.executeBlocking(() -> passwordHasher.hashIfNeeded(password), false)
                .compose(hashed -> redis.set(List.of(key, hashed)).mapEmpty());
    }

    /**
     * Remove a user
     */
    public Future<Void> removeUser(String username) {
        String key = USER_KEY_PREFIX + username;
        return redis.del(List.of(key))
                .mapEmpty();
    }
}
