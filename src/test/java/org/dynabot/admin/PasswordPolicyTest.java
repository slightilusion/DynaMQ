package org.dynabot.admin;

import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.handler.BodyHandler;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.dynabot.TestConfigs;
import org.dynabot.auth.RedisAuthProvider;
import org.dynabot.config.AppConfig;
import org.dynabot.testutil.FakeRedisSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(VertxExtension.class)
class PasswordPolicyTest {

    @Test
    void enforcesDefaultMinMaxLengthAndCharacterClassesWithoutEchoingPassword() {
        PasswordPolicy policy = new PasswordPolicy(12, 64, true, true, true, true);

        // 1-char password rejected
        Optional<String> oneChar = policy.validate("a");
        assertTrue(oneChar.isPresent());
        assertTrue(oneChar.get().contains("at least 12"));

        // 11-char password rejected
        String elevenChar = "Abcdef123!x";
        Optional<String> shortViolation = policy.validate(elevenChar);
        assertTrue(shortViolation.isPresent());
        assertFalse(shortViolation.get().contains(elevenChar), "Violation must never echo candidate password");

        // Over max length rejected
        String tooLong = "Aa1!" + "x".repeat(65);
        Optional<String> longViolation = policy.validate(tooLong);
        assertTrue(longViolation.isPresent());
        assertTrue(longViolation.get().contains("at most 64"));
        assertFalse(longViolation.get().contains(tooLong));

        // Missing uppercase
        String noUpper = "lowercase1234!";
        Optional<String> noUpperViolation = policy.validate(noUpper);
        assertTrue(noUpperViolation.isPresent());
        assertTrue(noUpperViolation.get().contains("uppercase"));
        assertFalse(noUpperViolation.get().contains(noUpper));

        // Missing lowercase
        String noLower = "UPPERCASE1234!";
        assertTrue(policy.validate(noLower).isPresent());

        // Missing digit
        String noDigit = "NoDigitsHere!!";
        assertTrue(policy.validate(noDigit).isPresent());

        // Missing special
        String noSpecial = "NoSpecial12345";
        assertTrue(policy.validate(noSpecial).isPresent());

        // Compliant password accepted
        assertTrue(policy.validate("StrongPass!123").isEmpty());
    }

    @Test
    void createUserEndpointRejectsWeakPasswordsWith400AndAcceptsCompliantWith201(
            Vertx vertx, VertxTestContext testContext) throws Throwable {
        FakeRedisSupport.InMemoryRedis redis = new FakeRedisSupport.InMemoryRedis();
        AppConfig config = new AppConfig(TestConfigs.withTestSecurity(new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("redis", new JsonObject().put("enabled", true))
                        .put("auth", new JsonObject().put("bcrypt-cost", 4)))));
        AdminController controller = new AdminController(vertx, config, redis.api(), null);

        Router router = Router.router(vertx);
        router.route().handler(BodyHandler.create());
        router.post("/api/admin/users").handler(controller::createUser);

        HttpServer server = vertx.createHttpServer().requestHandler(router);
        HttpClient client = vertx.createHttpClient();

        server.listen(0, "127.0.0.1")
                .compose(s -> {
                    int port = s.actualPort();
                    // 1. 1-character password -> 400
                    return postUser(client, port, "dev1", "x")
                            .compose(r -> {
                                testContext.verify(() -> {
                                    assertEquals(400, r.status);
                                    assertTrue(r.body.contains("at least 12"));
                                });
                                // 2. Missing special character -> 400 and never echoes password
                                return postUser(client, port, "dev1", "WeakPassword1234");
                            })
                            .compose(r -> {
                                testContext.verify(() -> {
                                    assertEquals(400, r.status);
                                    assertFalse(r.body.contains("WeakPassword1234"));
                                });
                                // 3. Compliant password -> 201 and BCrypt stored
                                return postUser(client, port, "dev1", "StrongDevice!123");
                            })
                            .compose(r -> {
                                testContext.verify(() -> {
                                    assertEquals(201, r.status);
                                    assertFalse(r.body.contains("StrongDevice!123"));
                                    String hash = redis.strings.get(RedisAuthProvider.USER_KEY_PREFIX + "dev1");
                                    assertNotNull(hash);
                                    assertTrue(hash.startsWith("$2a$"));
                                });
                                return s.close();
                            });
                })
                .onComplete(testContext.succeedingThenComplete());

        assertTrue(testContext.awaitCompletion(10, TimeUnit.SECONDS));
    }

    private static io.vertx.core.Future<HttpResp> postUser(HttpClient client, int port, String username, String password) {
        String payload = new JsonObject().put("username", username).put("password", password).encode();
        return client.request(HttpMethod.POST, port, "127.0.0.1", "/api/admin/users")
                .compose(req -> req.putHeader("Content-Type", "application/json").send(Buffer.buffer(payload)))
                .compose(resp -> resp.body().map(b -> new HttpResp(resp.statusCode(), b.toString())));
    }

    private record HttpResp(int status, String body) {
    }
}
