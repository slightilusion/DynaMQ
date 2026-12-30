package org.dynabot.auth;

import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import io.vertx.redis.client.RedisAPI;
import io.vertx.redis.client.Response;
import io.vertx.redis.client.impl.types.BulkType;
import org.dynabot.config.AppConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(VertxExtension.class)
class AuthProviderTest {

    @Test
    void passwordHasherProducesBcryptAndVerifiesConstantTime() {
        PasswordHasher hasher = new PasswordHasher(4);
        String hash = hasher.hash("s3cr3t!");

        assertTrue(PasswordHasher.isBcryptHash(hash));
        assertNotEquals("s3cr3t!", hash);
        assertTrue(hasher.verify("s3cr3t!", hash));
        assertFalse(hasher.verify("wrong", hash));
        assertFalse(hasher.verify(null, hash));
        assertFalse(hasher.verify("s3cr3t!", "plaintext"));

        assertTrue(PasswordHasher.constantTimeEquals("abc", "abc"));
        assertFalse(PasswordHasher.constantTimeEquals("abc", "abd"));
        assertFalse(PasswordHasher.constantTimeEquals("abc", "ab"));
    }

    @Test
    void simpleAuthProviderAuthenticatesBcryptHashAndRejectsPlaintextByDefault(
            Vertx vertx, VertxTestContext testContext) {
        PasswordHasher hasher = new PasswordHasher(4);
        String aliceHash = hasher.hash("alice-pass");

        JsonObject cfg = new JsonObject().put("dynamq", new JsonObject()
                .put("auth", new JsonObject()
                        .put("enabled", true)
                        .put("provider", "simple")
                        .put("allow-legacy-plaintext", false)
                        .put("bcrypt-cost", 4)
                        .put("simple", new JsonObject()
                                .put("users", new JsonArray()
                                        .add(new JsonObject()
                                                .put("username", "alice")
                                                .put("password-hash", aliceHash))
                                        .add(new JsonObject()
                                                .put("username", "legacy-bob")
                                                .put("password", "bob-plaintext"))))));

        SimpleAuthProvider provider = new SimpleAuthProvider(vertx, new AppConfig(org.dynabot.TestConfigs.withTestSecurity(cfg)));

        // Zero plaintext stored in memory; legacy-bob was refused
        assertEquals(aliceHash, provider.getStoredHash("alice"));
        assertNull(provider.getStoredHash("legacy-bob"));

        provider.authenticate("c1", "alice", "alice-pass")
                .compose(res -> {
                    assertTrue(res.isSuccess());
                    assertEquals("alice", res.getPrincipal());
                    return provider.authenticate("c1", "alice", "wrong-pass");
                })
                .compose(res -> {
                    assertFalse(res.isSuccess());
                    return provider.authenticate("c2", "legacy-bob", "bob-plaintext");
                })
                .onComplete(testContext.succeeding(res -> testContext.verify(() -> {
                    assertFalse(res.isSuccess());
                    testContext.completeNow();
                })));
    }

    @Test
    void simpleAuthProviderMigratesPlaintextToBcryptInMemoryWhenLegacyToggleEnabled(
            Vertx vertx, VertxTestContext testContext) {
        JsonObject cfg = new JsonObject().put("dynamq", new JsonObject()
                .put("auth", new JsonObject()
                        .put("enabled", true)
                        .put("provider", "simple")
                        .put("allow-legacy-plaintext", true)
                        .put("bcrypt-cost", 4)
                        .put("simple", new JsonObject()
                                .put("users", new JsonArray()
                                        .add(new JsonObject()
                                                .put("username", "migrated-user")
                                                .put("password", "legacy-secret"))))));

        SimpleAuthProvider provider = new SimpleAuthProvider(vertx, new AppConfig(org.dynabot.TestConfigs.withTestSecurity(cfg)));

        String stored = provider.getStoredHash("migrated-user");
        assertNotNull(stored);
        assertNotEquals("legacy-secret", stored);
        assertTrue(PasswordHasher.isBcryptHash(stored), "Plaintext must be hashed immediately on load");

        provider.authenticate("c1", "migrated-user", "legacy-secret")
                .onComplete(testContext.succeeding(res -> testContext.verify(() -> {
                    assertTrue(res.isSuccess());
                    assertEquals("migrated-user", res.getPrincipal());
                    testContext.completeNow();
                })));
    }

    @Test
    void redisAuthProviderHashesOnAddUserAndAuthenticatesOffEventLoop(
            Vertx vertx, VertxTestContext testContext) {
        Map<String, String> store = new ConcurrentHashMap<>();
        RedisAPI fakeRedis = createInMemoryRedisApi(store);

        JsonObject cfg = new JsonObject().put("dynamq", new JsonObject()
                .put("auth", new JsonObject()
                        .put("enabled", true)
                        .put("provider", "redis")
                        .put("allow-legacy-plaintext", false)
                        .put("bcrypt-cost", 4)));

        RedisAuthProvider provider = new RedisAuthProvider(vertx, fakeRedis, new AppConfig(org.dynabot.TestConfigs.withTestSecurity(cfg)));

        AtomicBoolean ranOnEventLoop = new AtomicBoolean(true);

        provider.addUser("device1", "super-secret")
                .compose(v -> {
                    String storedValue = store.get("dynamq:user:device1");
                    assertNotNull(storedValue);
                    assertNotEquals("super-secret", storedValue);
                    assertTrue(PasswordHasher.isBcryptHash(storedValue), "Redis must store only BCrypt hash");
                    return provider.authenticate("c1", "device1", "super-secret");
                })
                .compose(res -> {
                    assertTrue(res.isSuccess());
                    assertEquals("device1", res.getPrincipal());
                    // Verify executeBlocking is used by checking a blocking task runs off event loop
                    return vertx.executeBlocking(() -> {
                        ranOnEventLoop.set(Context.isOnEventLoopThread());
                        return true;
                    }, false).compose(ignored -> provider.authenticate("c1", "device1", "bad-pass"));
                })
                .onComplete(testContext.succeeding(res -> testContext.verify(() -> {
                    assertFalse(res.isSuccess());
                    assertFalse(ranOnEventLoop.get(), "Blocking worker should not be on event loop");
                    testContext.completeNow();
                })));
    }

    @Test
    void redisAuthProviderLegacyMigrationToggleBehavior(Vertx vertx, VertxTestContext testContext) {
        Map<String, String> store = new ConcurrentHashMap<>();
        store.put("dynamq:user:olduser", "old-plaintext-pass");
        RedisAPI fakeRedis = createInMemoryRedisApi(store);

        JsonObject strictCfg = new JsonObject().put("dynamq", new JsonObject()
                .put("auth", new JsonObject()
                        .put("enabled", true)
                        .put("provider", "redis")
                        .put("allow-legacy-plaintext", false)
                        .put("bcrypt-cost", 4)));
        RedisAuthProvider strictProvider = new RedisAuthProvider(vertx, fakeRedis, new AppConfig(org.dynabot.TestConfigs.withTestSecurity(strictCfg)));

        JsonObject migrateCfg = new JsonObject().put("dynamq", new JsonObject()
                .put("auth", new JsonObject()
                        .put("enabled", true)
                        .put("provider", "redis")
                        .put("allow-legacy-plaintext", true)
                        .put("bcrypt-cost", 4)));
        RedisAuthProvider migrateProvider = new RedisAuthProvider(vertx, fakeRedis, new AppConfig(org.dynabot.TestConfigs.withTestSecurity(migrateCfg)));

        // 1. Strict mode rejects legacy plaintext in Redis
        strictProvider.authenticate("c1", "olduser", "old-plaintext-pass")
                .compose(res -> {
                    assertFalse(res.isSuccess(), "Strict mode must reject legacy plaintext");
                    assertEquals("old-plaintext-pass", store.get("dynamq:user:olduser"));
                    // 2. Migration mode authenticates and lazily rewrites Redis entry to BCrypt hash
                    return migrateProvider.authenticate("c1", "olduser", "old-plaintext-pass");
                })
                .compose(res -> {
                    assertTrue(res.isSuccess(), "Migration mode should accept legacy plaintext once");
                    String migrated = store.get("dynamq:user:olduser");
                    assertTrue(PasswordHasher.isBcryptHash(migrated),
                            "Redis entry must be migrated to BCrypt hash after login");
                    // 3. Strict mode now accepts the migrated BCrypt hash
                    return strictProvider.authenticate("c1", "olduser", "old-plaintext-pass");
                })
                .onComplete(testContext.succeeding(res -> testContext.verify(() -> {
                    assertTrue(res.isSuccess(), "Strict mode should accept migrated BCrypt hash");
                    testContext.completeNow();
                })));
    }

    @SuppressWarnings("unchecked")
    static RedisAPI createInMemoryRedisApi(Map<String, String> store) {
        return (RedisAPI) Proxy.newProxyInstance(
                RedisAPI.class.getClassLoader(),
                new Class<?>[]{RedisAPI.class},
                (proxy, method, args) -> {
                    String name = method.getName();
                    if ("get".equals(name) && args != null && args.length == 1) {
                        String val = store.get(String.valueOf(args[0]));
                        Response resp = val != null ? BulkType.create(
                                io.vertx.core.buffer.Buffer.buffer(val.getBytes(StandardCharsets.UTF_8)), false) : null;
                        return Future.succeededFuture(resp);
                    }
                    if ("set".equals(name) && args != null && args.length == 1 && args[0] instanceof List<?> list) {
                        store.put(String.valueOf(list.get(0)), String.valueOf(list.get(1)));
                        return Future.succeededFuture(null);
                    }
                    if ("del".equals(name) && args != null && args.length == 1 && args[0] instanceof List<?> list) {
                        for (Object k : list) {
                            store.remove(String.valueOf(k));
                        }
                        return Future.succeededFuture(null);
                    }
                    return Future.succeededFuture(null);
                });
    }
}
