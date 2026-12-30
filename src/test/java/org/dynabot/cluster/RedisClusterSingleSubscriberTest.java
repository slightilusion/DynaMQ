package org.dynabot.cluster;

import io.vertx.core.DeploymentOptions;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;
import io.vertx.core.net.NetServer;
import io.vertx.core.net.NetSocket;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import io.vertx.mqtt.MqttClient;
import io.vertx.mqtt.MqttClientOptions;
import org.dynabot.DynaMQApplication;
import org.dynabot.config.AppConfig;
import org.dynabot.mqtt.MqttBrokerVerticle;
import org.dynabot.session.RedisSessionManager;
import org.dynabot.session.SessionManager;
import org.dynabot.subscription.SubscriptionManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(VertxExtension.class)
class RedisClusterSingleSubscriberTest {

    private static final int VERTICLE_INSTANCES = 8;

    private NetServer mockRedisServer;
    private ClusterMessageRouter clusterRouter;
    private RedisSessionManager redisSessionManager;
    private final List<MqttClient> clientsToClose = new ArrayList<>();

    @AfterEach
    void tearDown() {
        for (MqttClient client : clientsToClose) {
            try {
                if (client.isConnected()) {
                    client.disconnect();
                }
            } catch (Exception ignored) {
            }
        }
        clientsToClose.clear();
        if (clusterRouter != null) {
            clusterRouter.stop();
            clusterRouter = null;
        }
        if (redisSessionManager != null) {
            redisSessionManager.stop();
            redisSessionManager = null;
        }
        if (mockRedisServer != null) {
            mockRedisServer.close();
            mockRedisServer = null;
        }
    }

    private int findFreePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            socket.setReuseAddress(true);
            return socket.getLocalPort();
        }
    }

    /**
     * Minimal embedded RESP server supporting SUBSCRIBE, PUBSUB NUMSUB, PUBLISH, and basic KV commands
     * so tests can verify exact Redis PubSub subscriber counts without an external Redis daemon.
     */
    private static class MockRespServer {
        final Map<String, List<NetSocket>> channelSubscribers = new ConcurrentHashMap<>();
        final Map<String, String> kvStore = new ConcurrentHashMap<>();
        final CountDownLatch clusterPublishSubscribed = new CountDownLatch(1);
        final CountDownLatch kickChannelSubscribed = new CountDownLatch(1);

        Future<NetServer> start(Vertx vertx, int port) {
            NetServer server = vertx.createNetServer();
            server.connectHandler(socket -> {
                StringBuilder buf = new StringBuilder();
                socket.handler(data -> {
                    buf.append(data.toString(StandardCharsets.UTF_8));
                    List<String> cmd;
                    while ((cmd = tryParseRespArray(buf)) != null) {
                        handleCommand(socket, cmd);
                    }
                });
                socket.closeHandler(v -> {
                    channelSubscribers.values().forEach(list -> list.remove(socket));
                });
            });
            return server.listen(port, "127.0.0.1");
        }

        private List<String> tryParseRespArray(StringBuilder buf) {
            if (buf.length() == 0 || buf.charAt(0) != '*') {
                return null;
            }
            int lineEnd = buf.indexOf("\r\n");
            if (lineEnd == -1) {
                return null;
            }
            int count = Integer.parseInt(buf.substring(1, lineEnd));
            int pos = lineEnd + 2;
            List<String> parts = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                if (pos >= buf.length() || buf.charAt(pos) != '$') {
                    return null;
                }
                int lenEnd = buf.indexOf("\r\n", pos);
                if (lenEnd == -1) {
                    return null;
                }
                int len = Integer.parseInt(buf.substring(pos + 1, lenEnd));
                pos = lenEnd + 2;
                if (buf.length() < pos + len + 2) {
                    return null;
                }
                parts.add(buf.substring(pos, pos + len));
                pos += len + 2;
            }
            buf.delete(0, pos);
            return parts;
        }

        private void handleCommand(NetSocket socket, List<String> cmd) {
            if (cmd.isEmpty()) {
                return;
            }
            String op = cmd.get(0).toUpperCase();
            switch (op) {
                case "HELLO":
                    socket.write("-ERR unknown command 'HELLO'\r\n");
                    break;
                case "PING":
                    socket.write("+PONG\r\n");
                    break;
                case "SUBSCRIBE": {
                    int subCount = 0;
                    for (int i = 1; i < cmd.size(); i++) {
                        String channel = cmd.get(i);
                        channelSubscribers.computeIfAbsent(channel, k -> new CopyOnWriteArrayList<>()).add(socket);
                        subCount++;
                        String reply = "*3\r\n$9\r\nsubscribe\r\n$" + channel.length() + "\r\n" + channel
                                + "\r\n:" + subCount + "\r\n";
                        socket.write(reply);
                        if ("dynamq:cluster:publish".equals(channel)) {
                            clusterPublishSubscribed.countDown();
                        } else if ("dynamq:cluster:kick".equals(channel)) {
                            kickChannelSubscribed.countDown();
                        }
                    }
                    break;
                }
                case "PUBSUB": {
                    if (cmd.size() >= 3 && "NUMSUB".equalsIgnoreCase(cmd.get(1))) {
                        String ch = cmd.get(2);
                        int n = channelSubscribers.getOrDefault(ch, List.of()).size();
                        socket.write("*2\r\n$" + ch.length() + "\r\n" + ch + "\r\n:" + n + "\r\n");
                    } else {
                        socket.write("*0\r\n");
                    }
                    break;
                }
                case "PUBLISH": {
                    String ch = cmd.get(1);
                    String payload = cmd.get(2);
                    int delivered = publishToChannel(ch, payload);
                    socket.write(":" + delivered + "\r\n");
                    break;
                }
                case "SET": {
                    if (cmd.size() >= 3) {
                        kvStore.put(cmd.get(1), cmd.get(2));
                    }
                    socket.write("+OK\r\n");
                    break;
                }
                case "SETEX": {
                    if (cmd.size() >= 4) {
                        kvStore.put(cmd.get(1), cmd.get(3));
                    }
                    socket.write("+OK\r\n");
                    break;
                }
                case "GET": {
                    String val = cmd.size() >= 2 ? kvStore.get(cmd.get(1)) : null;
                    if (val == null) {
                        socket.write("$-1\r\n");
                    } else {
                        byte[] bytes = val.getBytes(StandardCharsets.UTF_8);
                        socket.write("$" + bytes.length + "\r\n" + val + "\r\n");
                    }
                    break;
                }
                case "DEL": {
                    int deleted = 0;
                    for (int i = 1; i < cmd.size(); i++) {
                        if (kvStore.remove(cmd.get(i)) != null) {
                            deleted++;
                        }
                    }
                    socket.write(":" + deleted + "\r\n");
                    break;
                }
                case "EXISTS": {
                    int exists = (cmd.size() >= 2 && kvStore.containsKey(cmd.get(1))) ? 1 : 0;
                    socket.write(":" + exists + "\r\n");
                    break;
                }
                case "KEYS":
                case "SMEMBERS":
                case "HGETALL": {
                    socket.write("*0\r\n");
                    break;
                }
                case "INCR":
                case "DECR": {
                    socket.write(":1\r\n");
                    break;
                }
                default:
                    socket.write("+OK\r\n");
                    break;
            }
        }

        int publishToChannel(String channel, String payload) {
            List<NetSocket> subs = channelSubscribers.getOrDefault(channel, List.of());
            byte[] payloadBytes = payload.getBytes(StandardCharsets.UTF_8);
            String frame = "*3\r\n$7\r\nmessage\r\n$" + channel.length() + "\r\n" + channel
                    + "\r\n$" + payloadBytes.length + "\r\n" + payload + "\r\n";
            Buffer buf = Buffer.buffer(frame, StandardCharsets.UTF_8.name());
            for (NetSocket s : subs) {
                s.write(buf);
            }
            return subs.size();
        }
    }

    private Future<Void> subscribeAndWait(MqttClient client, String topic, int qos) {
        io.vertx.core.Promise<Void> subackPromise = io.vertx.core.Promise.promise();
        client.subscribeCompletionHandler(suback -> subackPromise.tryComplete());
        return client.subscribe(topic, qos)
                .compose(packetId -> subackPromise.future());
    }

    @Test
    void testSingleRedisPubSubSubscriberPerNodeWithEightVerticles(Vertx vertx, VertxTestContext testContext)
            throws Exception {
        int mqttPort = findFreePort();
        int redisPort = findFreePort();
        String nodeName = "node-redis-1";

        MockRespServer resp = new MockRespServer();

        JsonObject rawConfig = new JsonObject()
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
                        .put("redis", new JsonObject()
                                .put("enabled", true)
                                .put("connection-string", "redis://127.0.0.1:" + redisPort))
                        .put("kafka", new JsonObject().put("enabled", false))
                        .put("metrics", new JsonObject().put("enabled", false)));
        AppConfig appConfig = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(rawConfig));

        int numSubs = 4;
        Map<String, AtomicInteger> receivedCounts = new ConcurrentHashMap<>();
        CountDownLatch remoteDeliveryLatch = new CountDownLatch(numSubs);

        resp.start(vertx, redisPort)
                .compose(server -> {
                    mockRedisServer = server;

                    // Wire node-shared managers exactly as DynaMQApplication does
                    SessionManager sessionManager = SessionManager.create(vertx, appConfig);
                    assertInstanceOf(RedisSessionManager.class, sessionManager);
                    redisSessionManager = (RedisSessionManager) sessionManager;
                    redisSessionManager.subscribeToKickCommands();

                    SubscriptionManager subscriptionManager = DynaMQApplication
                            .createSharedSubscriptionManager(vertx, appConfig);
                    clusterRouter = new ClusterMessageRouter(vertx, sessionManager, subscriptionManager, appConfig);

                    DeploymentOptions options = new DeploymentOptions()
                            .setInstances(VERTICLE_INSTANCES)
                            .setConfig(org.dynabot.TestConfigs.withTestSecurity(rawConfig));

                    return vertx.deployVerticle(
                            () -> new MqttBrokerVerticle(sessionManager, subscriptionManager, clusterRouter),
                            options);
                })
                .compose(depId -> {
                    List<Future<MqttClient>> subFutures = new ArrayList<>();
                    for (int i = 0; i < numSubs; i++) {
                        String cid = "redis-sub-" + i;
                        receivedCounts.put(cid, new AtomicInteger(0));
                        MqttClient c = MqttClient.create(vertx,
                                new MqttClientOptions().setClientId(cid).setCleanSession(true));
                        clientsToClose.add(c);
                        c.publishHandler(msg -> {
                            receivedCounts.get(cid).incrementAndGet();
                            remoteDeliveryLatch.countDown();
                        });
                        subFutures.add(c.connect(mqttPort, "127.0.0.1")
                                .compose(ack -> subscribeAndWait(c, "redis/broadcast", 1).map(c)));
                    }
                    return Future.all(subFutures);
                })
                .onSuccess(v -> {
                    vertx.executeBlocking(() -> {
                        assertTrue(resp.clusterPublishSubscribed.await(5, TimeUnit.SECONDS),
                                "ClusterMessageRouter must subscribe to dynamq:cluster:publish");
                        assertTrue(resp.kickChannelSubscribed.await(5, TimeUnit.SECONDS),
                                "RedisSessionManager must subscribe to dynamq:cluster:kick");
                        // Give all 8 verticles time in case any stray subscriptions would be opened
                        Thread.sleep(300);

                        testContext.verify(() -> {
                            assertEquals(1,
                                    resp.channelSubscribers.getOrDefault("dynamq:cluster:publish", List.of()).size(),
                                    "PUBSUB NUMSUB dynamq:cluster:publish must be exactly 1 per node, not 8");
                            assertEquals(1,
                                    resp.channelSubscribers.getOrDefault("dynamq:node:" + nodeName, List.of()).size(),
                                    "PUBSUB NUMSUB dynamq:node:<nodeId> must be exactly 1 per node, not 8");
                            assertEquals(1,
                                    resp.channelSubscribers.getOrDefault("dynamq:cluster:kick", List.of()).size(),
                                    "PUBSUB NUMSUB dynamq:cluster:kick must be exactly 1 per node, not 8");
                        });

                        // Simulate a remote cluster broadcast on dynamq:cluster:publish
                        String remoteBroadcast = new JsonObject()
                                .put("topic", "redis/broadcast")
                                .put("payload", Base64.getEncoder()
                                        .encodeToString("hello-from-remote".getBytes(StandardCharsets.UTF_8)))
                                .put("qos", 1)
                                .put("retain", false)
                                .put("excludeClientId", "remote-pub-1")
                                .put("sourceNode", "node-remote-2")
                                .encode();
                        resp.publishToChannel("dynamq:cluster:publish", remoteBroadcast);

                        // Also simulate a self-originated broadcast (must be ignored)
                        String selfBroadcast = new JsonObject()
                                .put("topic", "redis/broadcast")
                                .put("payload", Base64.getEncoder()
                                        .encodeToString("hello-from-self".getBytes(StandardCharsets.UTF_8)))
                                .put("qos", 1)
                                .put("retain", false)
                                .put("excludeClientId", "local-pub-1")
                                .put("sourceNode", nodeName)
                                .encode();
                        resp.publishToChannel("dynamq:cluster:publish", selfBroadcast);

                        boolean delivered = remoteDeliveryLatch.await(5, TimeUnit.SECONDS);
                        Thread.sleep(300);

                        testContext.verify(() -> {
                            assertTrue(delivered, "All local subscribers must receive the remote Redis broadcast");
                            for (int i = 0; i < numSubs; i++) {
                                String cid = "redis-sub-" + i;
                                assertEquals(1, receivedCounts.get(cid).get(),
                                        "Subscriber " + cid + " must receive exactly 1 copy from remote broadcast");
                            }
                        });
                        testContext.completeNow();
                        return null;
                    });
                })
                .onFailure(testContext::failNow);
    }
}
