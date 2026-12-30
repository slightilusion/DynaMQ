package org.dynabot.acl;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import io.vertx.redis.client.RedisAPI;
import io.vertx.redis.client.RedisConnection;
import io.vertx.redis.client.Response;
import io.vertx.redis.client.impl.types.BulkType;
import io.vertx.redis.client.impl.types.MultiType;
import io.vertx.redis.client.impl.types.SimpleStringType;
import org.dynabot.config.AppConfig;
import org.dynabot.testutil.FakeRedisSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(VertxExtension.class)
class AclRuleAndProviderTest {

    @Test
    void placeholderInterpolationIsolatesPerClientAndUserTopics() {
        AclRule clientRule = AclRule.builder()
                .id("client-isolation")
                .clientIdPattern("*")
                .usernamePattern("*")
                .action(AclProvider.ACTION_PUBLISH)
                .topicPattern("devices/${clientId}/#")
                .allow(true)
                .priority(10)
                .build();

        assertTrue(clientRule.matches("dev-1", "alice", AclProvider.ACTION_PUBLISH, "devices/dev-1/telemetry"));
        assertTrue(clientRule.matches("dev-1", "alice", AclProvider.ACTION_PUBLISH, "devices/dev-1"));
        assertFalse(clientRule.matches("dev-1", "alice", AclProvider.ACTION_PUBLISH, "devices/dev-2/telemetry"));
        assertFalse(clientRule.matches(null, "alice", AclProvider.ACTION_PUBLISH, "devices/dev-1/telemetry"));

        // Wildcard injection in clientId must not act as MQTT wildcard
        assertFalse(clientRule.matches("#", "alice", AclProvider.ACTION_PUBLISH, "devices/other/telemetry"));
        assertFalse(clientRule.matches("+", "alice", AclProvider.ACTION_PUBLISH, "devices/other/telemetry"));

        AclRule userRule = AclRule.builder()
                .id("user-isolation")
                .clientIdPattern("*")
                .usernamePattern("*")
                .action(AclProvider.ACTION_SUBSCRIBE)
                .topicPattern("tenants/${username}/events/+")
                .allow(true)
                .priority(10)
                .build();

        assertTrue(userRule.matches("c1", "tenant-a", AclProvider.ACTION_SUBSCRIBE, "tenants/tenant-a/events/login"));
        assertFalse(userRule.matches("c1", "tenant-a", AclProvider.ACTION_SUBSCRIBE, "tenants/tenant-b/events/login"));
        assertFalse(userRule.matches("c1", null, AclProvider.ACTION_SUBSCRIBE, "tenants/tenant-a/events/login"));
    }

    @Test
    void wildcardOverlapDetectsBroadSubscribeAgainstNarrowDenyRule() {
        AclRule denySecret = AclRule.builder()
                .id("deny-secret")
                .clientIdPattern("*")
                .usernamePattern("*")
                .action(AclProvider.ACTION_SUBSCRIBE)
                .topicPattern("sensors/secret/#")
                .allow(false)
                .priority(100)
                .build();

        // Overlapping wildcard filters must match the deny rule
        assertTrue(denySecret.matches("c1", "u1", AclProvider.ACTION_SUBSCRIBE, "#"));
        assertTrue(denySecret.matches("c1", "u1", AclProvider.ACTION_SUBSCRIBE, "sensors/#"));
        assertTrue(denySecret.matches("c1", "u1", AclProvider.ACTION_SUBSCRIBE, "sensors/+/temp"));
        assertTrue(denySecret.matches("c1", "u1", AclProvider.ACTION_SUBSCRIBE, "sensors/secret/+"));
        assertTrue(denySecret.matches("c1", "u1", AclProvider.ACTION_SUBSCRIBE, "sensors/secret/temp"));
        assertTrue(denySecret.matches("c1", "u1", AclProvider.ACTION_SUBSCRIBE, "sensors/secret"));

        // Non-overlapping filters must NOT match the deny rule
        assertFalse(denySecret.matches("c1", "u1", AclProvider.ACTION_SUBSCRIBE, "sensors/public/#"));
        assertFalse(denySecret.matches("c1", "u1", AclProvider.ACTION_SUBSCRIBE, "sensors/public/temp"));
        assertFalse(denySecret.matches("c1", "u1", AclProvider.ACTION_SUBSCRIBE, "actuators/#"));

        // Direct static helper tests
        assertTrue(AclRule.topicsOverlap("a/+/c", "a/b/+"));
        assertTrue(AclRule.topicsOverlap("a/b/#", "a/b"));
        assertTrue(AclRule.topicsOverlap("a/b", "a/b/#"));
        assertFalse(AclRule.topicsOverlap("a/b", "a/b/c/#"));
    }

    @Test
    void simpleAclProviderBlocksWildcardBypassAndSupportsAtomicUpdates(VertxTestContext testContext) {
        JsonObject cfg = new JsonObject().put("dynamq", new JsonObject()
                .put("acl", new JsonObject()
                        .put("enabled", true)
                        .put("provider", "simple")
                        .put("default-allow", false)
                        .put("rules", new JsonArray()
                                .add(new JsonObject()
                                        .put("id", "deny-secret")
                                        .put("action", "subscribe")
                                        .put("topic", "sensors/secret/#")
                                        .put("allow", false)
                                        .put("priority", 100))
                                .add(new JsonObject()
                                        .put("id", "allow-all-sensors")
                                        .put("action", "subscribe")
                                        .put("topic", "sensors/#")
                                        .put("allow", true)
                                        .put("priority", 10)))));

        SimpleAclProvider provider = new SimpleAclProvider(new AppConfig(org.dynabot.TestConfigs.withTestSecurity(cfg)));

        provider.checkPermission("c1", "u1", AclProvider.ACTION_SUBSCRIBE, "#")
                .compose(allowed -> {
                    assertFalse(allowed, "SUBSCRIBE # must be denied when sensors/secret/# is denied");
                    return provider.checkPermission("c1", "u1", AclProvider.ACTION_SUBSCRIBE, "sensors/#");
                })
                .compose(allowed -> {
                    assertFalse(allowed, "SUBSCRIBE sensors/# must be denied when sensors/secret/# is denied");
                    return provider.checkPermission("c1", "u1", AclProvider.ACTION_SUBSCRIBE, "sensors/public/#");
                })
                .compose(allowed -> {
                    assertTrue(allowed, "SUBSCRIBE sensors/public/# should be allowed");
                    return provider.checkPermission("c1", "u1", AclProvider.ACTION_SUBSCRIBE, "sensors/secret/temp");
                })
                .onComplete(testContext.succeeding(allowed -> testContext.verify(() -> {
                    assertFalse(allowed, "Concrete topic sensors/secret/temp must be denied");
                    testContext.completeNow();
                })));
    }

    @Test
    void concurrentRedisAclProviderReloadNeverExposesEmptyRuleList(Vertx vertx) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        List<AclRule> rulesV1 = List.of(
                AclRule.builder()
                        .id("deny-secret-v1")
                        .clientIdPattern("*")
                        .usernamePattern("*")
                        .action(AclProvider.ACTION_SUBSCRIBE)
                        .topicPattern("sensors/secret/#")
                        .allow(false)
                        .priority(100)
                        .build());
        List<AclRule> rulesV2 = List.of(
                AclRule.builder()
                        .id("deny-secret-v2")
                        .clientIdPattern("*")
                        .usernamePattern("*")
                        .action(AclProvider.ACTION_SUBSCRIBE)
                        .topicPattern("sensors/secret/#")
                        .allow(false)
                        .priority(100)
                        .build(),
                AclRule.builder()
                        .id("allow-public-v2")
                        .clientIdPattern("*")
                        .usernamePattern("*")
                        .action(AclProvider.ACTION_SUBSCRIBE)
                        .topicPattern("sensors/public/#")
                        .allow(true)
                        .priority(10)
                        .build());

        AtomicReference<String> redisPayload = new AtomicReference<>(mapper.writeValueAsString(rulesV1));
        RedisAPI fakeRedis = (RedisAPI) Proxy.newProxyInstance(
                RedisAPI.class.getClassLoader(),
                new Class<?>[]{RedisAPI.class},
                (proxy, method, args) -> {
                    if ("get".equals(method.getName())) {
                        String json = redisPayload.get();
                        Response resp = BulkType.create(Buffer.buffer(json.getBytes(StandardCharsets.UTF_8)), false);
                        return Future.succeededFuture(resp);
                    }
                    return Future.succeededFuture(null);
                });

        // default-allow = true so if an empty rule list were EVER observed, checkPermission would return true!
        JsonObject cfg = new JsonObject().put("dynamq", new JsonObject()
                .put("acl", new JsonObject()
                        .put("enabled", true)
                        .put("provider", "redis")
                        .put("default-allow", true)));

        RedisAclProvider provider = new RedisAclProvider(vertx, fakeRedis, new AppConfig(org.dynabot.TestConfigs.withTestSecurity(cfg)), false);
        provider.reload().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);

        AtomicBoolean stop = new AtomicBoolean(false);
        AtomicInteger emptyRuleBypasses = new AtomicInteger(0);
        AtomicInteger totalChecks = new AtomicInteger(0);
        CountDownLatch reloadDone = new CountDownLatch(1);

        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            // 3 reader threads hammering checkPermission continuously
            for (int t = 0; t < 3; t++) {
                pool.submit(() -> {
                    while (!stop.get()) {
                        Boolean allowed = provider.checkPermission(
                                "c1", "u1", AclProvider.ACTION_SUBSCRIBE, "sensors/secret/temp").result();
                        totalChecks.incrementAndGet();
                        if (Boolean.TRUE.equals(allowed)) {
                            emptyRuleBypasses.incrementAndGet();
                        }
                    }
                });
            }

            // 1 writer thread toggling between v1 and v2 via reload() 500 times
            String jsonV1 = mapper.writeValueAsString(rulesV1);
            String jsonV2 = mapper.writeValueAsString(rulesV2);
            pool.submit(() -> {
                try {
                    for (int i = 0; i < 500; i++) {
                        redisPayload.set((i % 2 == 0) ? jsonV2 : jsonV1);
                        provider.reload().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
                    }
                } catch (Exception e) {
                    throw new RuntimeException(e);
                } finally {
                    reloadDone.countDown();
                }
            });

            assertTrue(reloadDone.await(15, TimeUnit.SECONDS));
            stop.set(true);
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(5, TimeUnit.SECONDS);
        }

        assertTrue(totalChecks.get() > 100, "Expected many concurrent permission checks");
        assertEquals(0, emptyRuleBypasses.get(),
                "Concurrent reload() must NEVER expose an empty rule list to checkPermission()");
    }

    @Test
    void redisAclProviderReloadsImmediatelyOnAclSyncPubSubMessage(Vertx vertx) throws Exception {
        FakeRedisSupport.InMemoryRedis redis = new FakeRedisSupport.InMemoryRedis();
        JsonObject cfg = new JsonObject().put("dynamq", new JsonObject()
                .put("acl", new JsonObject()
                        .put("enabled", true)
                        .put("provider", "redis")
                        .put("default-allow", false)));

        RedisAclProvider provider = new RedisAclProvider(
                vertx, redis.api(), new AppConfig(org.dynabot.TestConfigs.withTestSecurity(cfg)), false);

        AtomicReference<Handler<Response>> messageHandler = new AtomicReference<>();
        AtomicBoolean subscribed = new AtomicBoolean(false);
        RedisConnection fakePubSub = (RedisConnection) Proxy.newProxyInstance(
                RedisConnection.class.getClassLoader(),
                new Class<?>[]{RedisConnection.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "handler":
                            @SuppressWarnings("unchecked")
                            Handler<Response> h = (Handler<Response>) args[0];
                            messageHandler.set(h);
                            return proxy;
                        case "send":
                            subscribed.set(true);
                            return Future.succeededFuture(SimpleStringType.OK);
                        case "close":
                            return Future.succeededFuture();
                        default:
                            return null;
                    }
                });

        provider.attachPubSubConnection(fakePubSub);
        assertTrue(subscribed.get(), "RedisAclProvider must subscribe to dynamq:acl:sync");
        assertNotNull(messageHandler.get());

        // Initially no rules -> default-allow=false denies publish
        assertFalse(provider.checkPermission("c1", "u1", AclProvider.ACTION_PUBLISH, "devices/1/data")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS));

        // Write rule atomically into Redis Hash as AdminController does
        AclRule allowRule = AclRule.builder()
                .id("rule-sync-1")
                .clientIdPattern("*")
                .usernamePattern("*")
                .action(AclProvider.ACTION_PUBLISH)
                .topicPattern("devices/+/data")
                .allow(true)
                .priority(50)
                .build();
        ObjectMapper mapper = new ObjectMapper();
        redis.api().hset(List.of(RedisAclProvider.ACL_RULES_HASH_KEY, allowRule.getId(), mapper.writeValueAsString(allowRule)));

        // Simulate Redis PubSub push on dynamq:acl:sync
        MultiType pubSubMsg = MultiType.create(3, false);
        pubSubMsg.add(FakeRedisSupport.bulk("message"));
        pubSubMsg.add(FakeRedisSupport.bulk(RedisAclProvider.ACL_SYNC_CHANNEL));
        pubSubMsg.add(FakeRedisSupport.bulk("{\"action\":\"add\",\"ruleId\":\"rule-sync-1\"}"));
        messageHandler.get().handle(pubSubMsg);

        // Rule should be active immediately after PubSub invalidation
        assertTrue(provider.checkPermission("c1", "u1", AclProvider.ACTION_PUBLISH, "devices/1/data")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS));
        provider.stop();
    }
}
