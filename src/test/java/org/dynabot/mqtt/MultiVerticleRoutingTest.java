package org.dynabot.mqtt;

import io.netty.handler.codec.mqtt.MqttQoS;
import io.vertx.core.DeploymentOptions;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import io.vertx.mqtt.MqttClient;
import io.vertx.mqtt.MqttClientOptions;
import org.dynabot.cluster.ClusterMessageRouter;
import org.dynabot.config.AppConfig;
import org.dynabot.session.ClientSession;
import org.dynabot.session.SessionManager;
import org.dynabot.subscription.SubscriptionManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(VertxExtension.class)
class MultiVerticleRoutingTest {

    private static final int VERTICLE_INSTANCES = 8;

    private ClusterMessageRouter clusterRouter;
    private final List<MqttClient> clientsToClose = new ArrayList<>();

    @org.junit.jupiter.api.BeforeEach
    void setUp() {
        ConnectionRateLimiter.resetSharedInstance();
    }

    @AfterEach
    void tearDown() {
        ConnectionRateLimiter.resetSharedInstance();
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
    }

    private int findFreePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            socket.setReuseAddress(true);
            return socket.getLocalPort();
        }
    }

    private JsonObject createSingleNodeConfig(int port, String nodeName) {
        return new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("server", new JsonObject()
                                .put("port", port)
                                .put("verticle-instances", VERTICLE_INSTANCES))
                        .put("auth", new JsonObject().put("enabled", false))
                        .put("acl", new JsonObject().put("enabled", false))
                        .put("cluster", new JsonObject()
                                .put("enabled", false)
                                .put("node-name", nodeName))
                        .put("redis", new JsonObject().put("enabled", false))
                        .put("kafka", new JsonObject().put("enabled", false))
                        .put("metrics", new JsonObject().put("enabled", false)));
    }

    private Future<String> deploySharedBroker(Vertx vertx, JsonObject rawConfig,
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
    void testSameNodeMultiVerticlePubSubDelivery(Vertx vertx, VertxTestContext testContext) throws Exception {
        int port = findFreePort();
        JsonObject rawConfig = createSingleNodeConfig(port, "node-local");
        AppConfig appConfig = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(rawConfig));

        SessionManager sessionManager = SessionManager.create(vertx, appConfig);
        SubscriptionManager subscriptionManager = SubscriptionManager.create(vertx);
        clusterRouter = new ClusterMessageRouter(vertx, sessionManager, subscriptionManager, appConfig);

        int numClients = 16;
        int messagesPerPublisher = 2;
        int numPublishers = 4;
        int expectedPerSubscriber = numPublishers * messagesPerPublisher;

        Map<String, AtomicInteger> receivedCounts = new ConcurrentHashMap<>();
        CountDownLatch allMessagesLatch = new CountDownLatch(numClients * expectedPerSubscriber);

        deploySharedBroker(vertx, rawConfig, sessionManager, subscriptionManager, clusterRouter)
                .compose(depId -> {
                    List<Future<MqttClient>> connectFutures = new ArrayList<>();
                    for (int i = 0; i < numClients; i++) {
                        String clientId = "sub-client-" + i;
                        receivedCounts.put(clientId, new AtomicInteger(0));
                        MqttClientOptions opts = new MqttClientOptions()
                                .setClientId(clientId)
                                .setCleanSession(true);
                        MqttClient client = MqttClient.create(vertx, opts);
                        clientsToClose.add(client);

                        client.publishHandler(msg -> {
                            receivedCounts.get(clientId).incrementAndGet();
                            allMessagesLatch.countDown();
                        });

                        Future<MqttClient> f = client.connect(port, "127.0.0.1")
                                .compose(ack -> subscribeAndWait(client, "telemetry/+/data", 1).map(client));
                        connectFutures.add(f);
                    }
                    return Future.all(connectFutures);
                })
                .compose(connected -> {
                    // Verify clients were distributed across multiple verticle instances and have Context recorded
                    List<Future<java.util.Optional<ClientSession>>> sessionFutures = new ArrayList<>();
                    for (int i = 0; i < numClients; i++) {
                        sessionFutures.add(sessionManager.getSession("sub-client-" + i));
                    }
                    return Future.all(sessionFutures).compose(sessions -> {
                        Set<String> verticleIds = ConcurrentHashMap.newKeySet();
                        for (int i = 0; i < numClients; i++) {
                            java.util.Optional<ClientSession> opt = sessions.resultAt(i);
                            assertTrue(opt.isPresent(), "Session must exist in shared SessionManager");
                            ClientSession s = opt.get();
                            assertNotNull(s.getVerticleId(), "verticleId must be recorded on ClientSession");
                            assertNotNull(s.getContext(), "Vert.x Context must be recorded on ClientSession");
                            verticleIds.add(s.getVerticleId());
                        }
                        assertTrue(verticleIds.size() > 1,
                                "Clients should be distributed across multiple verticle instances, found: "
                                        + verticleIds.size());

                        // Publish from multiple clients (across different verticles)
                        List<Future<Integer>> publishFutures = new ArrayList<>();
                        for (int p = 0; p < numPublishers; p++) {
                            MqttClient pubClient = clientsToClose.get(p);
                            for (int m = 0; m < messagesPerPublisher; m++) {
                                String payload = "msg-from-" + p + "-" + m;
                                publishFutures.add(pubClient.publish(
                                        "telemetry/dev" + p + "/data",
                                        Buffer.buffer(payload, StandardCharsets.UTF_8.name()),
                                        MqttQoS.AT_LEAST_ONCE,
                                        false,
                                        false));
                            }
                        }
                        return Future.all(publishFutures);
                    });
                })
                .onSuccess(v -> {
                    vertx.executeBlocking(() -> {
                        boolean completed = allMessagesLatch.await(10, TimeUnit.SECONDS);
                        // Wait briefly to ensure no extra duplicates arrive
                        Thread.sleep(300);
                        testContext.verify(() -> {
                            assertTrue(completed, "All subscribers on all verticles must receive 100% of publishes");
                            for (int i = 0; i < numClients; i++) {
                                String clientId = "sub-client-" + i;
                                assertEquals(expectedPerSubscriber, receivedCounts.get(clientId).get(),
                                        "Client " + clientId + " must receive exact count without drops or duplicates");
                            }
                        });
                        testContext.completeNow();
                        return null;
                    });
                })
                .onFailure(testContext::failNow);
    }

    @Test
    void testDuplicateClientReconnectAcrossVerticles(Vertx vertx, VertxTestContext testContext) throws Exception {
        int port = findFreePort();
        JsonObject rawConfig = createSingleNodeConfig(port, "node-dup");
        AppConfig appConfig = new AppConfig(org.dynabot.TestConfigs.withTestSecurity(rawConfig));

        SessionManager sessionManager = SessionManager.create(vertx, appConfig);
        SubscriptionManager subscriptionManager = SubscriptionManager.create(vertx);
        clusterRouter = new ClusterMessageRouter(vertx, sessionManager, subscriptionManager, appConfig);

        String dupClientId = "dup-client-1";
        AtomicBoolean oldClientClosed = new AtomicBoolean(false);
        CountDownLatch oldCloseLatch = new CountDownLatch(1);
        CountDownLatch newTopicLatch = new CountDownLatch(1);
        AtomicInteger oldTopicReceivedByNewClient = new AtomicInteger(0);
        AtomicInteger newTopicReceivedByNewClient = new AtomicInteger(0);

        deploySharedBroker(vertx, rawConfig, sessionManager, subscriptionManager, clusterRouter)
                .compose(depId -> {
                    // Connect first client with dupClientId and subscribe to "old/topic"
                    MqttClient oldClient = MqttClient.create(vertx,
                            new MqttClientOptions().setClientId(dupClientId).setCleanSession(true));
                    clientsToClose.add(oldClient);
                    oldClient.closeHandler(v -> {
                        oldClientClosed.set(true);
                        oldCloseLatch.countDown();
                    });

                    return oldClient.connect(port, "127.0.0.1")
                            .compose(ack -> subscribeAndWait(oldClient, "old/topic", 1))
                            .compose(subId -> sessionManager.getSession(dupClientId))
                            .compose(optFirst -> {
                                assertTrue(optFirst.isPresent());
                                String firstVerticleId = optFirst.get().getVerticleId();
                                assertNotNull(firstVerticleId);
                                assertTrue(subscriptionManager.findMatchingSubscribers("old/topic")
                                        .containsKey(dupClientId));

                                // Reconnect with the same clientId; Vert.x round-robins TCP connections across
                                // the 8 verticle instances so the next connection lands on a different verticle
                                MqttClient newClient = MqttClient.create(vertx,
                                        new MqttClientOptions().setClientId(dupClientId).setCleanSession(true));
                                clientsToClose.add(newClient);
                                newClient.publishHandler(msg -> {
                                    if ("old/topic".equals(msg.topicName())) {
                                        oldTopicReceivedByNewClient.incrementAndGet();
                                    } else if ("new/topic".equals(msg.topicName())) {
                                        newTopicReceivedByNewClient.incrementAndGet();
                                        newTopicLatch.countDown();
                                    }
                                });

                                return newClient.connect(port, "127.0.0.1")
                                        .compose(ack -> subscribeAndWait(newClient, "new/topic", 1))
                                        .compose(subId -> sessionManager.getSession(dupClientId))
                                        .compose(optSecond -> {
                                            assertTrue(optSecond.isPresent());
                                            String secondVerticleId = optSecond.get().getVerticleId();
                                            assertNotNull(secondVerticleId);
                                            assertNotEquals(firstVerticleId, secondVerticleId,
                                                    "Reconnected client should land on a different verticle instance");

                                            // Connect a helper publisher to test routing after takeover
                                            MqttClient publisher = MqttClient.create(vertx,
                                                    new MqttClientOptions().setClientId("helper-pub")
                                                            .setCleanSession(true));
                                            clientsToClose.add(publisher);

                                            return publisher.connect(port, "127.0.0.1")
                                                    .compose(ack -> publisher.publish("old/topic",
                                                            Buffer.buffer("stale-check"),
                                                            MqttQoS.AT_LEAST_ONCE, false, false))
                                                    .compose(id -> publisher.publish("new/topic",
                                                            Buffer.buffer("active-check"),
                                                            MqttQoS.AT_LEAST_ONCE, false, false));
                                        });
                            });
                })
                .onSuccess(v -> {
                    vertx.executeBlocking(() -> {
                        boolean oldClosed = oldCloseLatch.await(5, TimeUnit.SECONDS);
                        boolean newReceived = newTopicLatch.await(5, TimeUnit.SECONDS);
                        // Wait briefly so any async closeHandler on old verticle finishes
                        Thread.sleep(300);

                        testContext.verify(() -> {
                            assertTrue(oldClosed && oldClientClosed.get(),
                                    "Old endpoint must be disconnected cleanly on duplicate clientId reconnect");
                            assertTrue(newReceived,
                                    "New client must receive messages on new/topic");
                            assertEquals(0, oldTopicReceivedByNewClient.get(),
                                    "New client must not receive messages for old/topic");
                            assertEquals(1, newTopicReceivedByNewClient.get(),
                                    "New client must receive exactly 1 message on new/topic");
                            assertFalse(subscriptionManager.findMatchingSubscribers("old/topic")
                                    .containsKey(dupClientId),
                                    "Shared SubscriptionTree must have no stale subscription on old/topic");
                            assertTrue(subscriptionManager.findMatchingSubscribers("new/topic")
                                    .containsKey(dupClientId),
                                    "Shared SubscriptionTree must retain active subscription on new/topic");
                        });
                        testContext.completeNow();
                        return null;
                    });
                })
                .onFailure(testContext::failNow);
    }
}
