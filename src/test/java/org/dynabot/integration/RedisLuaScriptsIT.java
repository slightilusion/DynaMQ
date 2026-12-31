package org.dynabot.integration;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.redis.client.Redis;
import io.vertx.redis.client.RedisAPI;
import io.vertx.redis.client.RedisOptions;
import io.vertx.redis.client.Response;
import org.dynabot.TestConfigs;
import org.dynabot.cluster.NodeHealthMonitor;
import org.dynabot.config.AppConfig;
import org.dynabot.session.ClientSession;
import org.dynabot.session.OfflineMessage;
import org.dynabot.session.RedisOfflineMessageStore;
import org.dynabot.session.RedisSessionManager;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Real-Redis integration tests exercising all 6 production Lua scripts against a live Redis container:
 * <ol>
 *   <li>{@code RedisOfflineMessageStore.ENQUEUE_LUA_SCRIPT}</li>
 *   <li>{@code RedisOfflineMessageStore.DRAIN_LUA_SCRIPT}</li>
 *   <li>{@code RedisSessionManager.COMPARE_AND_DELETE_SCRIPT}</li>
 *   <li>{@code RedisSessionManager.COMPARE_AND_EXPIRE_SCRIPT}</li>
 *   <li>{@code RedisSessionManager.COMPARE_AND_DELETE_LWT_SCRIPT}</li>
 *   <li>{@code NodeHealthMonitor.CLAIM_FAILED_CONNECTION_SCRIPT}</li>
 * </ol>
 */
@Testcontainers
class RedisLuaScriptsIT {

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine")
            .withExposedPorts(6379);

    private static Vertx vertx;
    private static Redis redisClient;
    private static RedisAPI redisApi;
    private static String redisUrl;

    @BeforeAll
    static void setUpClass() {
        vertx = Vertx.vertx();
        redisUrl = "redis://" + REDIS.getHost() + ":" + REDIS.getMappedPort(6379);
        redisClient = Redis.createClient(vertx, new RedisOptions().setConnectionString(redisUrl));
        redisApi = RedisAPI.api(redisClient);
    }

    @AfterAll
    static void tearDownClass() throws Exception {
        if (redisClient != null) {
            redisClient.close();
        }
        if (vertx != null) {
            vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        }
    }

    @BeforeEach
    void flushRedis() throws Exception {
        await(redisApi.flushall(List.of()));
    }

    private AppConfig createConfig(String nodeName, int keepAliveMax, int offlineQueueMaxSize) {
        return new AppConfig(TestConfigs.withTestSecurity(new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("cluster", new JsonObject()
                                .put("enabled", true)
                                .put("node-name", nodeName))
                        .put("mqtt", new JsonObject()
                                .put("keep-alive-max", keepAliveMax)
                                .put("session-expiry", 3600)
                                .put("offline-queue-max-size", offlineQueueMaxSize))
                        .put("redis", new JsonObject()
                                .put("enabled", true)
                                .put("connection-string", redisUrl))
                        .put("kafka", new JsonObject().put("enabled", false)))));
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    @Test
    void offlineMessageStoreEnqueueAndDrainLuaScriptsExecuteAtomicallyOnRealRedis() throws Exception {
        AppConfig config = createConfig("node-1", 60, 3);
        RedisOfflineMessageStore store = new RedisOfflineMessageStore(vertx, config);
        String clientId = "offline-client-1";

        // Enqueue 5 messages into a queue bounded to maxQueueSize=3 -> drops oldest 2 (msg-1, msg-2)
        for (int i = 1; i <= 5; i++) {
            OfflineMessage msg = OfflineMessage.builder()
                    .topic("sensors/temp/" + i)
                    .payload(("payload-" + i).getBytes(StandardCharsets.UTF_8))
                    .qos(1)
                    .retain(false)
                    .timestamp(System.currentTimeMillis() + i)
                    .build();
            await(store.enqueue(clientId, msg));
        }

        // Verify ENQUEUE_LUA_SCRIPT bounded the list to 3 and applied a positive TTL
        String key = RedisOfflineMessageStore.OFFLINE_KEY_PREFIX + clientId;
        Response llen = await(redisApi.llen(key));
        assertEquals(3, llen.toInteger(), "ENQUEUE_LUA_SCRIPT must trim list to maxQueueSize=3");

        Response ttl = await(redisApi.ttl(key));
        assertTrue(ttl.toLong() > 0 && ttl.toLong() <= 3600,
                "ENQUEUE_LUA_SCRIPT must set EXPIRE TTL on offline queue key, got ttl=" + ttl.toLong());

        // Drain via DRAIN_LUA_SCRIPT and verify FIFO order of the newest 3 messages
        List<OfflineMessage> drained = await(store.drain(clientId));
        assertEquals(3, drained.size());
        assertEquals("sensors/temp/3", drained.get(0).getTopic());
        assertEquals("payload-3", new String(drained.get(0).getPayload(), StandardCharsets.UTF_8));
        assertEquals("sensors/temp/4", drained.get(1).getTopic());
        assertEquals("sensors/temp/5", drained.get(2).getTopic());

        // Verify DRAIN_LUA_SCRIPT atomically deleted the key
        Response existsAfterDrain = await(redisApi.exists(List.of(key)));
        assertEquals(0, existsAfterDrain.toInteger(), "DRAIN_LUA_SCRIPT must delete key after drain");

        List<OfflineMessage> secondDrain = await(store.drain(clientId));
        assertTrue(secondDrain.isEmpty(), "Second drain must return empty list");
    }

    @Test
    void sessionManagerCompareAndDeleteScriptDeletesOnlyMatchingEpochOnRealRedis() throws Exception {
        AppConfig config = createConfig("node-1", 60, 100);
        RedisSessionManager manager = new RedisSessionManager(vertx, config, redisApi);

        ClientSession session = await(manager.createSession("cas-del-client", false));
        String connKey = RedisSessionManager.CONNECTION_KEY_PREFIX + "cas-del-client";
        String expectedVal = RedisSessionManager.formatConnectionValue("node-1", session.getConnectionId());
        assertEquals(expectedVal, await(redisApi.get(connKey)).toString());

        // Mismatched connectionId must NOT delete the connection key
        await(manager.releaseConnection("cas-del-client", "stale-connection-id"));
        Response afterMismatch = await(redisApi.get(connKey));
        assertNotNull(afterMismatch, "COMPARE_AND_DELETE_SCRIPT must preserve key when epoch mismatches");
        assertEquals(expectedVal, afterMismatch.toString());
        assertEquals(1, await(redisApi.sismember(RedisSessionManager.ACTIVE_CONNECTIONS_KEY, "cas-del-client")).toInteger());

        // Matching connectionId must delete the connection key and remove from active set
        await(manager.releaseConnection("cas-del-client", session.getConnectionId()));
        assertNull(await(redisApi.get(connKey)), "COMPARE_AND_DELETE_SCRIPT must delete key when epoch matches");
        assertEquals(0, await(redisApi.sismember(RedisSessionManager.ACTIVE_CONNECTIONS_KEY, "cas-del-client")).toInteger());
    }

    @Test
    void sessionManagerCompareAndExpireScriptRefreshesTtlOnlyForMatchingEpochOnRealRedis() throws Exception {
        AppConfig config = createConfig("node-1", 60, 100); // connectionTtl = keepAliveMax * 2 = 120s
        RedisSessionManager manager = new RedisSessionManager(vertx, config, redisApi);

        ClientSession session = await(manager.createSession("cas-exp-client", false));
        session.setWillMessage(ClientSession.WillMessage.builder()
                .topic("devices/cas-exp-client/status")
                .payload("offline".getBytes(StandardCharsets.UTF_8))
                .qos(1)
                .retain(false)
                .build());
        await(manager.updateSession(session));

        String connKey = RedisSessionManager.CONNECTION_KEY_PREFIX + "cas-exp-client";
        // Shrink TTL to 10s so we can observe whether COMPARE_AND_EXPIRE_SCRIPT extends it back to 120s
        await(redisApi.expire(List.of(connKey, "10")));

        // Mismatched epoch session must NOT extend TTL
        ClientSession staleSession = ClientSession.builder()
                .clientId("cas-exp-client")
                .nodeId("node-1")
                .connectionId("wrong-epoch-id")
                .build();
        staleSession.setLastConnectionRefreshMillis(0L);
        await(manager.refreshConnectionTtl(staleSession));

        long ttlAfterMismatch = await(redisApi.ttl(connKey)).toLong();
        assertTrue(ttlAfterMismatch > 0 && ttlAfterMismatch <= 10,
                "COMPARE_AND_EXPIRE_SCRIPT must not extend TTL on mismatch, got ttl=" + ttlAfterMismatch);

        // Matching epoch must extend TTL back to ~120s
        session.setLastConnectionRefreshMillis(0L);
        await(manager.refreshConnectionTtl(session));

        long ttlAfterMatch = await(redisApi.ttl(connKey)).toLong();
        assertTrue(ttlAfterMatch > 60 && ttlAfterMatch <= 120,
                "COMPARE_AND_EXPIRE_SCRIPT must extend TTL to ~120s on match, got ttl=" + ttlAfterMatch);
    }

    @Test
    void sessionManagerCompareAndDeleteLwtScriptDeletesOnlyMatchingConnectionIdOnRealRedis() throws Exception {
        AppConfig config = createConfig("node-1", 60, 100);
        RedisSessionManager manager = new RedisSessionManager(vertx, config, redisApi);

        ClientSession session = await(manager.createSession("cas-lwt-client", false));
        session.setWillMessage(ClientSession.WillMessage.builder()
                .topic("devices/cas-lwt-client/lwt")
                .payload("disconnected".getBytes(StandardCharsets.UTF_8))
                .qos(1)
                .retain(false)
                .build());
        await(manager.updateSession(session));

        String lwtKey = RedisSessionManager.LWT_KEY_PREFIX + "cas-lwt-client";
        assertNotNull(await(redisApi.get(lwtKey)));

        // Mismatched connectionId must NOT delete LWT
        await(manager.clearWillMessage("cas-lwt-client", "different-connection-id"));
        assertNotNull(await(redisApi.get(lwtKey)),
                "COMPARE_AND_DELETE_LWT_SCRIPT must preserve LWT when connectionId mismatches");

        // Matching connectionId must delete LWT
        await(manager.clearWillMessage("cas-lwt-client", session.getConnectionId()));
        assertNull(await(redisApi.get(lwtKey)),
                "COMPARE_AND_DELETE_LWT_SCRIPT must delete LWT when connectionId matches");
    }

    @Test
    void nodeHealthMonitorClaimFailedConnectionScriptClaimsAtomicallyAndExactlyOnceOnRealRedis() throws Exception {
        AppConfig node1Config = createConfig("node-1", 60, 100);
        AppConfig node2Config = createConfig("node-2", 60, 100);
        AppConfig node3Config = createConfig("node-3", 60, 100);

        RedisSessionManager node1Sessions = new RedisSessionManager(vertx, node1Config, redisApi);
        RedisSessionManager node2Sessions = new RedisSessionManager(vertx, node2Config, redisApi);
        RedisSessionManager node3Sessions = new RedisSessionManager(vertx, node3Config, redisApi);

        await(redisApi.sadd(List.of("dynamq:nodes:active", "node-1", "node-2", "node-3")));

        // Client with LWT on failed node-1
        ClientSession doomed = await(node1Sessions.createSession("sensor-dead", false));
        doomed.setWillMessage(ClientSession.WillMessage.builder()
                .topic("devices/sensor-dead/status")
                .payload("offline".getBytes(StandardCharsets.UTF_8))
                .qos(1)
                .retain(true)
                .build());
        await(node1Sessions.updateSession(doomed));

        // Client on healthy node-2
        await(node2Sessions.createSession("sensor-healthy", false));

        // Client that moved from node-1 to node-3 before failover ran
        await(node1Sessions.createSession("sensor-moved", false));
        ClientSession moved = await(node3Sessions.createSession("sensor-moved", false));

        AtomicInteger publishCount = new AtomicInteger(0);
        List<String> published = new CopyOnWriteArrayList<>();
        NodeHealthMonitor.WillMessagePublisher publisher = (cid, topic, payload, qos, retain) -> {
            publishCount.incrementAndGet();
            published.add(cid + "|" + topic + "|" + payload.toString(StandardCharsets.UTF_8) + "|" + qos.value() + "|" + retain);
            return Future.succeededFuture();
        };

        NodeHealthMonitor monitor2 = new NodeHealthMonitor(vertx, node2Config, node2Sessions, redisApi, publisher);
        NodeHealthMonitor monitor3 = new NodeHealthMonitor(vertx, node3Config, node3Sessions, redisApi, publisher);

        // Concurrent failover across surviving nodes -> CLAIM_FAILED_CONNECTION_SCRIPT guarantees single claim
        var both = await(Future.all(
                monitor2.handleNodeFailure("node-1"),
                monitor3.handleNodeFailure("node-1")));

        NodeHealthMonitor.FailoverResult r2 = both.resultAt(0);
        NodeHealthMonitor.FailoverResult r3 = both.resultAt(1);

        assertEquals(1, r2.cleanedConnections() + r3.cleanedConnections(),
                "Stale connection on node-1 must be claimed exactly once");
        assertEquals(1, r2.publishedWills() + r3.publishedWills(),
                "LWT must be published exactly once across concurrent monitors");
        assertEquals(1, publishCount.get());
        assertEquals(List.of("sensor-dead|devices/sensor-dead/status|offline|1|true"), published);

        // Verify Redis state after real Lua execution
        assertNull(await(redisApi.get(RedisSessionManager.CONNECTION_KEY_PREFIX + "sensor-dead")));
        assertNull(await(redisApi.get(RedisSessionManager.LWT_KEY_PREFIX + "sensor-dead")));
        assertEquals(0, await(redisApi.sismember(RedisSessionManager.ACTIVE_CONNECTIONS_KEY, "sensor-dead")).toInteger());

        // Healthy and reconnected clients remain untouched
        assertNotNull(await(redisApi.get(RedisSessionManager.CONNECTION_KEY_PREFIX + "sensor-healthy")));
        assertEquals("node-3:" + moved.getConnectionId(),
                await(redisApi.get(RedisSessionManager.CONNECTION_KEY_PREFIX + "sensor-moved")).toString());
        assertEquals(0, await(redisApi.sismember("dynamq:nodes:active", "node-1")).toInteger());
    }
}
