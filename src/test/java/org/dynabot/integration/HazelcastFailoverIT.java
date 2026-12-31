package org.dynabot.integration;

import com.hazelcast.cluster.MembershipEvent;
import com.hazelcast.cluster.MembershipListener;
import com.hazelcast.config.Config;
import com.hazelcast.core.HazelcastInstance;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.VertxOptions;
import io.vertx.core.json.JsonObject;
import io.vertx.redis.client.Redis;
import io.vertx.redis.client.RedisAPI;
import io.vertx.redis.client.RedisOptions;
import io.vertx.spi.cluster.hazelcast.HazelcastClusterManager;
import org.dynabot.TestConfigs;
import org.dynabot.cluster.ClusterConfigLoader;
import org.dynabot.cluster.NodeHealthMonitor;
import org.dynabot.config.AppConfig;
import org.dynabot.metrics.MetricsVerticle;
import org.dynabot.session.ClientSession;
import org.dynabot.session.RedisSessionManager;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Multi-node Hazelcast cluster failover integration test backed by a real Redis container.
 * Starts two clustered Vert.x nodes, terminates one node abruptly, detects membership loss,
 * and verifies stale connection cleanup and Last Will (LWT) publication by {@link NodeHealthMonitor}.
 */
@Testcontainers
class HazelcastFailoverIT {

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine")
            .withExposedPorts(6379);

    private static int findFreePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            socket.setReuseAddress(true);
            return socket.getLocalPort();
        }
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS);
    }

    private Config buildLoopbackHazelcastConfig(String clusterName, int port, String members) {
        Map<String, String> env = Map.of(
                "DYNAMQ_HAZELCAST_CLUSTER_NAME", clusterName,
                "DYNAMQ_HAZELCAST_PORT", String.valueOf(port),
                "DYNAMQ_HAZELCAST_KUBERNETES_ENABLED", "false",
                "DYNAMQ_HAZELCAST_TCPIP_ENABLED", "true",
                "DYNAMQ_HAZELCAST_MEMBERS", members,
                "DYNAMQ_HAZELCAST_SPLIT_BRAIN_ENABLED", "false",
                "DYNAMQ_HAZELCAST_QUORUM_SIZE", "2"
        );
        Config config = ClusterConfigLoader.loadConfig(env, new Properties());
        config.getNetworkConfig().setPortAutoIncrement(false);
        config.getNetworkConfig().getInterfaces().setEnabled(true).addInterface("127.0.0.1");
        config.setProperty("hazelcast.phone.home.enabled", "false");
        config.setProperty("hazelcast.wait.seconds.before.join", "1");
        return config;
    }

    private AppConfig createNodeConfig(String nodeName, String redisUrl) {
        return new AppConfig(TestConfigs.withTestSecurity(new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("cluster", new JsonObject()
                                .put("enabled", true)
                                .put("node-name", nodeName))
                        .put("mqtt", new JsonObject()
                                .put("keep-alive-max", 60)
                                .put("session-expiry", 3600))
                        .put("redis", new JsonObject()
                                .put("enabled", true)
                                .put("connection-string", redisUrl))
                        .put("kafka", new JsonObject().put("enabled", false)))));
    }

    @Test
    void terminatingClusteredHazelcastNodeTriggersStaleConnectionCleanupAndLwtDeliveryOnRealRedis() throws Exception {
        MetricsVerticle.resetInMemoryMetrics();
        String redisUrl = "redis://" + REDIS.getHost() + ":" + REDIS.getMappedPort(6379);
        String clusterName = "dynamq-failover-it-" + UUID.randomUUID().toString().substring(0, 8);

        int port1 = findFreePort();
        int port2 = findFreePort();
        while (port2 == port1) {
            port2 = findFreePort();
        }
        String members = "127.0.0.1:" + port1 + ",127.0.0.1:" + port2;

        HazelcastClusterManager cm1 = new HazelcastClusterManager(buildLoopbackHazelcastConfig(clusterName, port1, members));
        HazelcastClusterManager cm2 = new HazelcastClusterManager(buildLoopbackHazelcastConfig(clusterName, port2, members));

        Vertx vertx1 = null;
        Vertx vertx2 = null;
        Redis redis1 = null;
        Redis redis2 = null;

        try {
            vertx1 = await(Vertx.builder().with(new VertxOptions()).withClusterManager(cm1).buildClustered());
            vertx2 = await(Vertx.builder().with(new VertxOptions()).withClusterManager(cm2).buildClustered());

            HazelcastInstance hz1 = cm1.getHazelcastInstance();
            HazelcastInstance hz2 = cm2.getHazelcastInstance();

            // Verify both Vert.x nodes formed a 2-node Hazelcast cluster
            long joinDeadline = System.currentTimeMillis() + 15_000;
            while (hz2.getCluster().getMembers().size() < 2 && System.currentTimeMillis() < joinDeadline) {
                Thread.sleep(100);
            }
            assertEquals(2, hz2.getCluster().getMembers().size(),
                    "Both clustered Vert.x nodes must join the same Hazelcast cluster");

            redis1 = Redis.createClient(vertx1, new RedisOptions().setConnectionString(redisUrl));
            redis2 = Redis.createClient(vertx2, new RedisOptions().setConnectionString(redisUrl));
            RedisAPI api1 = RedisAPI.api(redis1);
            RedisAPI api2 = RedisAPI.api(redis2);
            await(api2.flushall(List.of()));

            AppConfig node1Config = createNodeConfig("hz-node-1", redisUrl);
            AppConfig node2Config = createNodeConfig("hz-node-2", redisUrl);

            RedisSessionManager node1Sessions = new RedisSessionManager(vertx1, node1Config, api1);
            RedisSessionManager node2Sessions = new RedisSessionManager(vertx2, node2Config, api2);

            // Register active nodes in Redis
            await(api2.sadd(List.of("dynamq:nodes:active", "hz-node-1", "hz-node-2")));

            // Client with LWT connected on node-1
            ClientSession failingClient = await(node1Sessions.createSession("iot-node1-client", false));
            failingClient.setWillMessage(ClientSession.WillMessage.builder()
                    .topic("devices/iot-node1-client/status")
                    .payload("node1-crashed".getBytes(StandardCharsets.UTF_8))
                    .qos(1)
                    .retain(true)
                    .build());
            await(node1Sessions.updateSession(failingClient));

            // Healthy client connected on surviving node-2
            await(node2Sessions.createSession("iot-node2-client", false));

            List<String> deliveredLwt = new CopyOnWriteArrayList<>();
            NodeHealthMonitor survivingMonitor = new NodeHealthMonitor(
                    vertx2, node2Config, node2Sessions, api2,
                    (clientId, topic, payload, qos, retain) -> {
                        deliveredLwt.add(clientId + "|" + topic + "|"
                                + payload.toString(StandardCharsets.UTF_8) + "|" + qos.value() + "|" + retain);
                        return Future.succeededFuture();
                    });

            CountDownLatch memberRemovedLatch = new CountDownLatch(1);
            AtomicReference<NodeHealthMonitor.FailoverResult> failoverResultRef = new AtomicReference<>();
            AtomicReference<Throwable> failoverErrorRef = new AtomicReference<>();

            hz2.getCluster().addMembershipListener(new MembershipListener() {
                @Override
                public void memberAdded(MembershipEvent membershipEvent) {
                    // no-op
                }

                @Override
                public void memberRemoved(MembershipEvent membershipEvent) {
                    survivingMonitor.handleNodeFailure("hz-node-1")
                            .onSuccess(res -> {
                                failoverResultRef.set(res);
                                memberRemovedLatch.countDown();
                            })
                            .onFailure(err -> {
                                failoverErrorRef.set(err);
                                memberRemovedLatch.countDown();
                            });
                }
            });

            // Abruptly terminate node-1's Hazelcast instance to simulate node crash
            hz1.getLifecycleService().terminate();

            assertTrue(memberRemovedLatch.await(20, TimeUnit.SECONDS),
                    "Surviving Hazelcast node must detect member removal and execute failover cleanup");
            assertNull(failoverErrorRef.get(), "Failover cleanup must succeed without error");

            NodeHealthMonitor.FailoverResult result = failoverResultRef.get();
            assertNotNull(result);
            assertEquals("hz-node-1", result.failedNodeId());
            assertEquals(1, result.cleanedConnections(), "Exactly 1 stale connection from hz-node-1 must be cleaned");
            assertEquals(1, result.publishedWills(), "Exactly 1 LWT must be published");
            assertEquals(1, hz2.getCluster().getMembers().size(), "Cluster must shrink to 1 surviving member");

            // Verify LWT delivery payload and flags
            assertEquals(List.of("iot-node1-client|devices/iot-node1-client/status|node1-crashed|1|true"), deliveredLwt);

            // Verify real Redis state after failover
            assertNull(await(api2.get(RedisSessionManager.CONNECTION_KEY_PREFIX + "iot-node1-client")),
                    "Stale connection key must be deleted from Redis");
            assertNull(await(api2.get(RedisSessionManager.LWT_KEY_PREFIX + "iot-node1-client")),
                    "Consumed LWT key must be deleted from Redis");
            assertEquals(0, await(api2.sismember(RedisSessionManager.ACTIVE_CONNECTIONS_KEY, "iot-node1-client")).toInteger());
            assertEquals(0, await(api2.sismember("dynamq:nodes:active", "hz-node-1")).toInteger());

            // Surviving node's client connection must remain intact
            assertNotNull(await(api2.get(RedisSessionManager.CONNECTION_KEY_PREFIX + "iot-node2-client")));
            assertEquals(1, await(api2.sismember(RedisSessionManager.ACTIVE_CONNECTIONS_KEY, "iot-node2-client")).toInteger());
            assertEquals(1, await(api2.sismember("dynamq:nodes:active", "hz-node-2")).toInteger());
        } finally {
            if (redis1 != null) {
                try {
                    redis1.close();
                } catch (Exception ignored) {
                }
            }
            if (redis2 != null) {
                try {
                    redis2.close();
                } catch (Exception ignored) {
                }
            }
            if (vertx1 != null) {
                try {
                    vertx1.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
                } catch (Exception ignored) {
                }
            }
            if (vertx2 != null) {
                try {
                    vertx2.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
                } catch (Exception ignored) {
                }
            }
        }
    }
}
