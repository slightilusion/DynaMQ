package org.dynabot.cluster;

import com.hazelcast.config.Config;
import io.netty.handler.codec.mqtt.MqttQoS;
import io.vertx.core.DeploymentOptions;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.VertxOptions;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import io.vertx.mqtt.MqttClient;
import io.vertx.mqtt.MqttClientOptions;
import io.vertx.spi.cluster.hazelcast.HazelcastClusterManager;
import org.dynabot.config.AppConfig;
import org.dynabot.mqtt.MqttBrokerVerticle;
import org.dynabot.session.SessionManager;
import org.dynabot.subscription.SubscriptionManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.io.IOException;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(VertxExtension.class)
class ClusteredRoutingTest {

    private static final int VERTICLE_INSTANCES = 8;

    private Vertx nodeAVertx;
    private Vertx nodeBVertx;
    private ClusterMessageRouter routerA;
    private ClusterMessageRouter routerB;
    private final List<MqttClient> clientsToClose = new ArrayList<>();

    @AfterEach
    void tearDown() throws Exception {
        for (MqttClient client : clientsToClose) {
            try {
                if (client.isConnected()) {
                    client.disconnect();
                }
            } catch (Exception ignored) {
            }
        }
        clientsToClose.clear();

        if (routerA != null) {
            routerA.stop();
            routerA = null;
        }
        if (routerB != null) {
            routerB.stop();
            routerB = null;
        }
        if (nodeAVertx != null) {
            nodeAVertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
            nodeAVertx = null;
        }
        if (nodeBVertx != null) {
            nodeBVertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
            nodeBVertx = null;
        }
    }

    private int findFreePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            socket.setReuseAddress(true);
            return socket.getLocalPort();
        }
    }

    private VertxOptions createLoopbackClusterOptions(String clusterName, int hzPort, int peerHzPort) {
        Config hzConfig = new Config();
        hzConfig.setClusterName(clusterName);
        hzConfig.getNetworkConfig().setPort(hzPort).setPortAutoIncrement(false);
        hzConfig.getNetworkConfig().getInterfaces().setEnabled(true).addInterface("127.0.0.1");
        hzConfig.getNetworkConfig().getJoin().getMulticastConfig().setEnabled(false);
        hzConfig.getNetworkConfig().getJoin().getTcpIpConfig()
                .setEnabled(true)
                .addMember("127.0.0.1:" + hzPort)
                .addMember("127.0.0.1:" + peerHzPort);

        VertxOptions options = new VertxOptions()
                .setClusterManager(new HazelcastClusterManager(hzConfig));
        options.getEventBusOptions().setHost("127.0.0.1");
        return options;
    }

    private JsonObject createClusterNodeConfig(int mqttPort, String nodeName) {
        return new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("server", new JsonObject()
                                .put("port", mqttPort)
                                .put("verticle-instances", VERTICLE_INSTANCES))
                        .put("auth", new JsonObject().put("enabled", false))
                        .put("acl", new JsonObject().put("enabled", false))
                        .put("cluster", new JsonObject()
                                .put("enabled", true)
                                .put("type", "hazelcast")
                                .put("node-name", nodeName))
                        .put("redis", new JsonObject().put("enabled", false))
                        .put("kafka", new JsonObject().put("enabled", false))
                        .put("metrics", new JsonObject().put("enabled", false)));
    }

    private Future<String> deployBrokerNode(Vertx vertx, JsonObject rawConfig,
            SessionManager sessionManager, SubscriptionManager subscriptionManager,
            ClusterMessageRouter router) {
        DeploymentOptions options = new DeploymentOptions()
                .setInstances(VERTICLE_INSTANCES)
                .setConfig(org.dynabot.TestConfigs.withTestSecurity(rawConfig));
        return vertx.deployVerticle(
                () -> new MqttBrokerVerticle(sessionManager, subscriptionManager, router),
                options);
    }

    private Future<Void> subscribeAndWait(MqttClient client, String topic, int qos) {
        io.vertx.core.Promise<Void> subackPromise = io.vertx.core.Promise.promise();
        client.subscribeCompletionHandler(suback -> subackPromise.tryComplete());
        return client.subscribe(topic, qos)
                .compose(packetId -> subackPromise.future());
    }

    @Test
    void testTwoNodeClusteredBroadcastZeroDuplicatesZeroEchoes(VertxTestContext testContext) throws Exception {
        int mqttPortA = findFreePort();
        int mqttPortB = findFreePort();
        int hzPortA = findFreePort();
        int hzPortB = findFreePort();
        String clusterName = "dynamq-test-" + UUID.randomUUID().toString().substring(0, 8);

        int subsPerNode = 4;
        int numMessages = 5;

        Map<String, AtomicInteger> nodeACounts = new ConcurrentHashMap<>();
        Map<String, AtomicInteger> nodeBCounts = new ConcurrentHashMap<>();
        CountDownLatch totalExpectedLatch = new CountDownLatch((subsPerNode * 2) * numMessages);

        // Start Node A and Node B in parallel so Hazelcast TCP/IP join forms cleanly
        Future<Vertx> startA = Vertx.clusteredVertx(createLoopbackClusterOptions(clusterName, hzPortA, hzPortB));
        Future<Vertx> startB = Vertx.clusteredVertx(createLoopbackClusterOptions(clusterName, hzPortB, hzPortA));

        Future.all(startA, startB)
                .compose(nodes -> {
                    nodeAVertx = nodes.resultAt(0);
                    nodeBVertx = nodes.resultAt(1);

                    JsonObject cfgA = createClusterNodeConfig(mqttPortA, "node-A");
                    JsonObject cfgB = createClusterNodeConfig(mqttPortB, "node-B");
                    AppConfig appCfgA = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(cfgA));
                    AppConfig appCfgB = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(cfgB));

                    SessionManager smA = SessionManager.create(nodeAVertx, appCfgA);
                    SubscriptionManager subA = SubscriptionManager.create(nodeAVertx);
                    routerA = new ClusterMessageRouter(nodeAVertx, smA, subA, appCfgA);

                    SessionManager smB = SessionManager.create(nodeBVertx, appCfgB);
                    SubscriptionManager subB = SubscriptionManager.create(nodeBVertx);
                    routerB = new ClusterMessageRouter(nodeBVertx, smB, subB, appCfgB);

                    return Future.all(
                            deployBrokerNode(nodeAVertx, cfgA, smA, subA, routerA),
                            deployBrokerNode(nodeBVertx, cfgB, smB, subB, routerB));
                })
                .compose(deployed -> {
                    List<Future<MqttClient>> subFutures = new ArrayList<>();

                    // Subscribers on Node A
                    for (int i = 0; i < subsPerNode; i++) {
                        String cid = "nodeA-sub-" + i;
                        nodeACounts.put(cid, new AtomicInteger(0));
                        MqttClient c = MqttClient.create(nodeAVertx,
                                new MqttClientOptions().setClientId(cid).setCleanSession(true));
                        clientsToClose.add(c);
                        c.publishHandler(msg -> {
                            nodeACounts.get(cid).incrementAndGet();
                            totalExpectedLatch.countDown();
                        });
                        subFutures.add(c.connect(mqttPortA, "127.0.0.1")
                                .compose(ack -> subscribeAndWait(c, "cluster/events", 1).map(c)));
                    }

                    // Subscribers on Node B
                    for (int i = 0; i < subsPerNode; i++) {
                        String cid = "nodeB-sub-" + i;
                        nodeBCounts.put(cid, new AtomicInteger(0));
                        MqttClient c = MqttClient.create(nodeBVertx,
                                new MqttClientOptions().setClientId(cid).setCleanSession(true));
                        clientsToClose.add(c);
                        c.publishHandler(msg -> {
                            nodeBCounts.get(cid).incrementAndGet();
                            totalExpectedLatch.countDown();
                        });
                        subFutures.add(c.connect(mqttPortB, "127.0.0.1")
                                .compose(ack -> subscribeAndWait(c, "cluster/events", 1).map(c)));
                    }

                    // Publisher on Node A
                    MqttClient pubA = MqttClient.create(nodeAVertx,
                            new MqttClientOptions().setClientId("nodeA-pub").setCleanSession(true));
                    clientsToClose.add(pubA);
                    subFutures.add(pubA.connect(mqttPortA, "127.0.0.1").map(ack -> pubA));

                    return Future.all(subFutures).map(v -> pubA);
                })
                .compose(pubA -> {
                    List<Future<Integer>> pubs = new ArrayList<>();
                    for (int m = 0; m < numMessages; m++) {
                        pubs.add(pubA.publish("cluster/events",
                                Buffer.buffer("cluster-msg-" + m),
                                MqttQoS.AT_LEAST_ONCE, false, false));
                    }
                    return Future.all(pubs);
                })
                .onSuccess(v -> {
                    nodeAVertx.executeBlocking(() -> {
                        boolean completed = totalExpectedLatch.await(15, TimeUnit.SECONDS);
                        // Wait extra time to catch any delayed duplicates or echoes across Hazelcast
                        Thread.sleep(600);

                        testContext.verify(() -> {
                            assertTrue(completed, "All subscribers on Node A and Node B must receive all messages");
                            for (int i = 0; i < subsPerNode; i++) {
                                String cidB = "nodeB-sub-" + i;
                                assertEquals(numMessages, nodeBCounts.get(cidB).get(),
                                        "Node B subscriber " + cidB + " must receive exactly 1 copy per publish");

                                String cidA = "nodeA-sub-" + i;
                                assertEquals(numMessages, nodeACounts.get(cidA).get(),
                                        "Node A subscriber " + cidA + " must receive exactly 1 copy with zero echoes");
                            }
                        });
                        testContext.completeNow();
                        return null;
                    });
                })
                .onFailure(testContext::failNow);
    }
}
