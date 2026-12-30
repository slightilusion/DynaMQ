package org.dynabot.benchmark;

import io.netty.handler.codec.mqtt.MqttQoS;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.mqtt.MqttClient;
import io.vertx.mqtt.MqttClientOptions;
import lombok.extern.slf4j.Slf4j;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Self-contained MQTT load-testing and benchmark harness for DynaMQ.
 * Uses Vert.x {@link MqttClient} with zero external dependencies and can be
 * invoked either programmatically (from JUnit verification tests) or via CLI:
 * <pre>
 * java -cp target/DynaMQ-1.0-SNAPSHOT.jar org.dynabot.benchmark.MqttBenchmarkRunner --scenario all
 * </pre>
 */
@Slf4j
public class MqttBenchmarkRunner {

    private final Vertx vertx;

    public MqttBenchmarkRunner(Vertx vertx) {
        this.vertx = vertx;
    }

    public static void main(String[] args) {
        BenchmarkConfig config;
        try {
            config = BenchmarkConfig.fromArgs(args);
        } catch (IllegalArgumentException e) {
            System.err.println("Error: " + e.getMessage());
            System.err.println();
            System.err.println(BenchmarkConfig.usage());
            return;
        }

        if (config.isHelpRequested()) {
            System.out.println(BenchmarkConfig.usage());
            return;
        }

        Vertx vertx = Vertx.vertx();
        try {
            MqttBenchmarkRunner runner = new MqttBenchmarkRunner(vertx);
            List<BenchmarkStats.ScenarioReport> reports = runner.run(config)
                    .toCompletionStage()
                    .toCompletableFuture()
                    .get(Math.max(60L, config.getTimeoutSeconds() * 5L), TimeUnit.SECONDS);

            if (config.isJsonOutput()) {
                JsonArray scenarios = new JsonArray();
                for (BenchmarkStats.ScenarioReport report : reports) {
                    scenarios.add(report.toJson());
                }
                JsonObject output = new JsonObject()
                        .put("targets", config.getTargets().stream().map(BenchmarkConfig.Target::toString).toList())
                        .put("scenario", config.getScenario())
                        .put("results", scenarios);
                System.out.println(output.encodePrettily());
            } else {
                System.out.println("=== DynaMQ Benchmark Results ===");
                System.out.println("Targets: " + config.getTargets());
                for (BenchmarkStats.ScenarioReport report : reports) {
                    System.out.println(report.formatHuman());
                }
            }
        } catch (Exception e) {
            System.err.println("Benchmark failed: " + e.getMessage());
            log.error("Benchmark execution failed", e);
        } finally {
            try {
                vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
            } catch (Exception ignored) {
                // best-effort shutdown
            }
        }
    }

    /**
     * Executes the scenario(s) specified in {@code config}.
     */
    public Future<List<BenchmarkStats.ScenarioReport>> run(BenchmarkConfig config) {
        List<BenchmarkStats.ScenarioReport> reports = new ArrayList<>();
        String scenario = config.getScenario();

        if (BenchmarkConfig.SCENARIO_CONNECTIONS.equals(scenario)) {
            return runConnectionsScenario(config).map(List::of);
        }
        if (BenchmarkConfig.SCENARIO_PUBSUB.equals(scenario)) {
            return runPubSubScenario(config).map(List::of);
        }
        if (BenchmarkConfig.SCENARIO_SHARED.equals(scenario)) {
            return runSharedSubscriptionScenario(config).map(List::of);
        }
        if (BenchmarkConfig.SCENARIO_BACKPRESSURE.equals(scenario)) {
            return runBackpressureScenario(config).map(List::of);
        }
        if (BenchmarkConfig.SCENARIO_ALL.equals(scenario)) {
            return runConnectionsScenario(config)
                    .compose(r -> {
                        reports.add(r);
                        return runPubSubScenario(config);
                    })
                    .compose(r -> {
                        reports.add(r);
                        return runSharedSubscriptionScenario(config);
                    })
                    .compose(r -> {
                        reports.add(r);
                        return runBackpressureScenario(config);
                    })
                    .map(r -> {
                        reports.add(r);
                        return List.copyOf(reports);
                    });
        }
        return Future.failedFuture(new IllegalArgumentException("Unsupported scenario: " + scenario));
    }

    /**
     * Scenario 1: Concurrent client connections and clean disconnect lifecycle.
     */
    public Future<BenchmarkStats.ScenarioReport> runConnectionsScenario(BenchmarkConfig config) {
        BenchmarkStats stats = new BenchmarkStats();
        List<MqttClient> clients = new ArrayList<>(config.getClients());
        String runId = shortId();
        long startMs = System.currentTimeMillis();

        List<Future<Void>> connectFutures = new ArrayList<>(config.getClients());
        for (int i = 0; i < config.getClients(); i++) {
            BenchmarkConfig.Target target = targetForIndex(config, i);
            MqttClient client = createClient(config, "bench-conn-" + runId + "-" + i);
            clients.add(client);

            long t0 = System.nanoTime();
            Future<Void> connectFuture = client.connect(target.port(), target.host())
                    .onSuccess(ack -> {
                        stats.recordLatencyNanos(System.nanoTime() - t0);
                        stats.incrementConnected();
                    })
                    .onFailure(err -> stats.incrementFailed())
                    .compose(ack -> Future.<Void>succeededFuture(), err -> Future.succeededFuture());
            connectFutures.add(connectFuture);
        }

        return Future.all(connectFutures)
                .compose(cf -> disconnectAll(clients, stats))
                .map(v -> {
                    long durationMs = Math.max(1L, System.currentTimeMillis() - startMs);
                    double connRate = (stats.getConnectedCount() * 1000.0) / durationMs;
                    Map<String, Object> details = new LinkedHashMap<>();
                    details.put("requestedClients", config.getClients());
                    details.put("targets", config.getTargets().size());
                    return new BenchmarkStats.ScenarioReport(
                            BenchmarkConfig.SCENARIO_CONNECTIONS,
                            durationMs,
                            stats.getConnectedCount(),
                            stats.getDisconnectedCount(),
                            0L,
                            0L,
                            stats.getFailedCount(),
                            connRate,
                            stats.computeLatencySummary(),
                            details);
                });
    }

    /**
     * Scenario 2: QoS 0/1/2 publish/subscribe throughput and end-to-end latency percentiles.
     * When multiple targets are configured, publishers connect to target[0] and subscribers
     * connect to the remaining target(s) to exercise cross-node cluster routing.
     */
    public Future<BenchmarkStats.ScenarioReport> runPubSubScenario(BenchmarkConfig config) {
        BenchmarkStats stats = new BenchmarkStats();
        String runId = shortId();
        String topicBase = config.getTopicPrefix() + "/pubsub/" + runId;
        String filter = topicBase + "/+";
        MqttQoS qos = MqttQoS.valueOf(config.getQos());

        int subCount = Math.max(1, config.getSubscribers());
        int pubCount = Math.max(1, config.getClients());
        long totalToPublish = (long) pubCount * config.getMessagesPerClient();
        long expectedDeliveries = totalToPublish * subCount;

        List<MqttClient> subscribers = new ArrayList<>(subCount);
        List<MqttClient> publishers = new ArrayList<>(pubCount);
        AtomicLong lastReceivedMs = new AtomicLong(System.currentTimeMillis());
        Promise<Void> deliveryComplete = Promise.promise();

        List<Future<Void>> subFutures = new ArrayList<>(subCount);
        for (int i = 0; i < subCount; i++) {
            BenchmarkConfig.Target target = subscriberTarget(config, i);
            MqttClient sub = createClient(config, "bench-sub-" + runId + "-" + i);
            subscribers.add(sub);

            sub.publishHandler(msg -> {
                long nowNanos = System.nanoTime();
                long sentNanos = decodeTimestampNanos(msg.payload());
                if (sentNanos > 0L && nowNanos >= sentNanos) {
                    stats.recordLatencyNanos(nowNanos - sentNanos);
                }
                lastReceivedMs.set(System.currentTimeMillis());
                stats.incrementReceived();
                if (stats.getReceivedCount() >= expectedDeliveries) {
                    deliveryComplete.tryComplete();
                }
            });

            Future<Void> sf = sub.connect(target.port(), target.host())
                    .onSuccess(ack -> stats.incrementConnected())
                    .compose(ack -> subscribeAndWait(sub, filter, config.getQos()))
                    .onFailure(err -> stats.incrementFailed());
            subFutures.add(sf);
        }

        List<Future<Void>> pubConnectFutures = new ArrayList<>(pubCount);
        for (int i = 0; i < pubCount; i++) {
            BenchmarkConfig.Target target = publisherTarget(config, i);
            MqttClient pub = createClient(config, "bench-pub-" + runId + "-" + i);
            publishers.add(pub);
            pubConnectFutures.add(pub.connect(target.port(), target.host())
                    .onSuccess(ack -> stats.incrementConnected())
                    .onFailure(err -> stats.incrementFailed())
                    .mapEmpty());
        }

        long[] publishStartMs = new long[1];

        return Future.all(subFutures)
                .compose(v -> Future.all(pubConnectFutures))
                .compose(v -> {
                    publishStartMs[0] = System.currentTimeMillis();
                    List<Future<Void>> pubTaskFutures = new ArrayList<>(pubCount);
                    for (int p = 0; p < pubCount; p++) {
                        MqttClient pub = publishers.get(p);
                        String topic = topicBase + "/p" + p;
                        pubTaskFutures.add(publishSequentially(
                                pub, topic, config.getMessagesPerClient(), qos, config.getPayloadBytes(), false, stats));
                    }
                    return Future.all(pubTaskFutures);
                })
                .compose(v -> awaitDeliveries(deliveryComplete, lastReceivedMs, config.getQos() == 0, config.getTimeoutSeconds()))
                .compose(v -> {
                    List<MqttClient> allClients = new ArrayList<>(subscribers.size() + publishers.size());
                    allClients.addAll(publishers);
                    allClients.addAll(subscribers);
                    return disconnectAll(allClients, stats);
                })
                .map(v -> {
                    long durationMs = Math.max(1L, System.currentTimeMillis() - publishStartMs[0]);
                    double throughput = (stats.getReceivedCount() * 1000.0) / durationMs;
                    Map<String, Object> details = new LinkedHashMap<>();
                    details.put("qos", config.getQos());
                    details.put("publishers", pubCount);
                    details.put("subscribers", subCount);
                    details.put("expectedDeliveries", expectedDeliveries);
                    details.put("payloadBytes", config.getPayloadBytes());
                    details.put("crossNode", config.getTargets().size() > 1);
                    return new BenchmarkStats.ScenarioReport(
                            BenchmarkConfig.SCENARIO_PUBSUB + "-qos" + config.getQos(),
                            durationMs,
                            stats.getConnectedCount(),
                            stats.getDisconnectedCount(),
                            stats.getSentCount(),
                            stats.getReceivedCount(),
                            stats.getFailedCount(),
                            throughput,
                            stats.computeLatencySummary(),
                            details);
                });
    }

    /**
     * Scenario 3: Shared subscriptions ($share/{group}/{filter}) load-balancing distribution.
     */
    public Future<BenchmarkStats.ScenarioReport> runSharedSubscriptionScenario(BenchmarkConfig config) {
        BenchmarkStats stats = new BenchmarkStats();
        String runId = shortId();
        String topicBase = config.getTopicPrefix() + "/shared/" + runId;
        String sharedFilter = "$share/" + config.getSharedGroup() + "/" + topicBase + "/+";
        MqttQoS qos = MqttQoS.valueOf(config.getQos());

        int subCount = Math.max(2, config.getSubscribers());
        int pubCount = Math.max(1, Math.min(config.getClients(), 4));
        int totalMessages = Math.max(subCount * 5, pubCount * config.getMessagesPerClient());
        int messagesPerPub = Math.max(1, totalMessages / pubCount);
        long expectedDeliveries = (long) pubCount * messagesPerPub;

        List<MqttClient> subscribers = new ArrayList<>(subCount);
        List<MqttClient> publishers = new ArrayList<>(pubCount);
        List<AtomicInteger> perSubCounts = new ArrayList<>(subCount);
        AtomicLong lastReceivedMs = new AtomicLong(System.currentTimeMillis());
        Promise<Void> deliveryComplete = Promise.promise();

        List<Future<Void>> subFutures = new ArrayList<>(subCount);
        for (int i = 0; i < subCount; i++) {
            BenchmarkConfig.Target target = targetForIndex(config, i);
            MqttClient sub = createClient(config, "bench-share-sub-" + runId + "-" + i);
            subscribers.add(sub);
            AtomicInteger subCounter = new AtomicInteger();
            perSubCounts.add(subCounter);

            sub.publishHandler(msg -> {
                long nowNanos = System.nanoTime();
                long sentNanos = decodeTimestampNanos(msg.payload());
                if (sentNanos > 0L && nowNanos >= sentNanos) {
                    stats.recordLatencyNanos(nowNanos - sentNanos);
                }
                subCounter.incrementAndGet();
                lastReceivedMs.set(System.currentTimeMillis());
                stats.incrementReceived();
                if (stats.getReceivedCount() >= expectedDeliveries) {
                    deliveryComplete.tryComplete();
                }
            });

            subFutures.add(sub.connect(target.port(), target.host())
                    .onSuccess(ack -> stats.incrementConnected())
                    .compose(ack -> subscribeAndWait(sub, sharedFilter, config.getQos()))
                    .onFailure(err -> stats.incrementFailed()));
        }

        List<Future<Void>> pubConnectFutures = new ArrayList<>(pubCount);
        for (int i = 0; i < pubCount; i++) {
            BenchmarkConfig.Target target = targetForIndex(config, i);
            MqttClient pub = createClient(config, "bench-share-pub-" + runId + "-" + i);
            publishers.add(pub);
            pubConnectFutures.add(pub.connect(target.port(), target.host())
                    .onSuccess(ack -> stats.incrementConnected())
                    .onFailure(err -> stats.incrementFailed())
                    .mapEmpty());
        }

        long[] startMs = new long[1];

        return Future.all(subFutures)
                .compose(v -> Future.all(pubConnectFutures))
                .compose(v -> {
                    startMs[0] = System.currentTimeMillis();
                    List<Future<Void>> pubTasks = new ArrayList<>(pubCount);
                    for (int p = 0; p < pubCount; p++) {
                        MqttClient pub = publishers.get(p);
                        String topic = topicBase + "/w" + p;
                        pubTasks.add(publishSequentially(
                                pub, topic, messagesPerPub, qos, config.getPayloadBytes(), false, stats));
                    }
                    return Future.all(pubTasks);
                })
                .compose(v -> awaitDeliveries(deliveryComplete, lastReceivedMs, config.getQos() == 0, config.getTimeoutSeconds()))
                .compose(v -> {
                    List<MqttClient> allClients = new ArrayList<>(subscribers.size() + publishers.size());
                    allClients.addAll(publishers);
                    allClients.addAll(subscribers);
                    return disconnectAll(allClients, stats);
                })
                .map(v -> {
                    long durationMs = Math.max(1L, System.currentTimeMillis() - startMs[0]);
                    double throughput = (stats.getReceivedCount() * 1000.0) / durationMs;
                    List<Integer> counts = perSubCounts.stream().map(AtomicInteger::get).toList();
                    int minSub = counts.stream().mapToInt(Integer::intValue).min().orElse(0);
                    int maxSub = counts.stream().mapToInt(Integer::intValue).max().orElse(0);

                    Map<String, Object> details = new LinkedHashMap<>();
                    details.put("sharedFilter", sharedFilter);
                    details.put("subscribers", subCount);
                    details.put("expectedDeliveries", expectedDeliveries);
                    details.put("perSubscriberCounts", counts);
                    details.put("minPerSubscriber", minSub);
                    details.put("maxPerSubscriber", maxSub);
                    return new BenchmarkStats.ScenarioReport(
                            BenchmarkConfig.SCENARIO_SHARED,
                            durationMs,
                            stats.getConnectedCount(),
                            stats.getDisconnectedCount(),
                            stats.getSentCount(),
                            stats.getReceivedCount(),
                            stats.getFailedCount(),
                            throughput,
                            stats.computeLatencySummary(),
                            details);
                });
    }

    /**
     * Scenario 4: Backpressure & bounded retain-store burst test.
     * Publishes a burst of retained messages across distinct topics and a high-rate stream
     * to verify bounded memory/queue behavior, then checks broker liveness with a probe round-trip.
     */
    public Future<BenchmarkStats.ScenarioReport> runBackpressureScenario(BenchmarkConfig config) {
        BenchmarkStats stats = new BenchmarkStats();
        String runId = shortId();
        String retainPrefix = config.getTopicPrefix() + "/retain/" + runId;
        String burstTopic = config.getTopicPrefix() + "/burst/" + runId;
        String probeTopic = config.getTopicPrefix() + "/probe/" + runId;
        int burstCount = Math.max(20, config.getMessagesPerClient());
        int payloadSize = Math.max(256, config.getPayloadBytes());

        BenchmarkConfig.Target target = targetForIndex(config, 0);
        MqttClient publisher = createClient(config, "bench-bp-pub-" + runId);
        MqttClient burstSub = createClient(config, "bench-bp-sub-" + runId);
        MqttClient probeClient = createClient(config, "bench-bp-probe-" + runId);

        Promise<Boolean> probeReceived = Promise.promise();
        long startMs = System.currentTimeMillis();

        burstSub.publishHandler(msg -> stats.incrementReceived());
        probeClient.publishHandler(msg -> {
            if (probeTopic.equals(msg.topicName())) {
                long nowNanos = System.nanoTime();
                long sentNanos = decodeTimestampNanos(msg.payload());
                if (sentNanos > 0L && nowNanos >= sentNanos) {
                    stats.recordLatencyNanos(nowNanos - sentNanos);
                }
                probeReceived.tryComplete(true);
            }
        });

        return burstSub.connect(target.port(), target.host())
                .onSuccess(ack -> stats.incrementConnected())
                .compose(ack -> subscribeAndWait(burstSub, burstTopic, 1))
                .compose(v -> publisher.connect(target.port(), target.host()))
                .onSuccess(ack -> stats.incrementConnected())
                .compose(ack -> {
                    // 1. Burst retained publishes across distinct topics to exercise bounded retain cache
                    List<Future<Void>> retainPublishes = new ArrayList<>(burstCount);
                    for (int i = 0; i < burstCount; i++) {
                        String topic = retainPrefix + "/t" + i;
                        Buffer payload = buildTimedPayload(payloadSize);
                        Future<Void> f = publisher.publish(topic, payload, MqttQoS.AT_LEAST_ONCE, false, true)
                                .onSuccess(id -> stats.incrementSent())
                                .onFailure(err -> stats.incrementFailed())
                                .compose(id -> Future.<Void>succeededFuture(), err -> Future.succeededFuture());
                        retainPublishes.add(f);
                    }
                    // 2. Concurrent burst to a single subscriber to exercise outbound queue / inflight caps
                    List<Future<Void>> streamPublishes = new ArrayList<>(burstCount);
                    for (int i = 0; i < burstCount; i++) {
                        Buffer payload = buildTimedPayload(payloadSize);
                        Future<Void> f = publisher.publish(burstTopic, payload, MqttQoS.AT_LEAST_ONCE, false, false)
                                .onSuccess(id -> stats.incrementSent())
                                .onFailure(err -> stats.incrementFailed())
                                .compose(id -> Future.<Void>succeededFuture(), err -> Future.succeededFuture());
                        streamPublishes.add(f);
                    }
                    List<Future<Void>> all = new ArrayList<>(retainPublishes.size() + streamPublishes.size());
                    all.addAll(retainPublishes);
                    all.addAll(streamPublishes);
                    return Future.all(all).mapEmpty();
                })
                .compose(v -> probeClient.connect(target.port(), target.host()))
                .onSuccess(ack -> stats.incrementConnected())
                .compose(ack -> subscribeAndWait(probeClient, probeTopic, 1))
                .compose(v -> probeClient.publish(probeTopic, buildTimedPayload(64), MqttQoS.AT_LEAST_ONCE, false, false))
                .compose(id -> {
                    Promise<Boolean> waitProbe = Promise.promise();
                    long timerId = vertx.setTimer(Math.min(5000L, config.getTimeoutSeconds() * 1000L),
                            t -> waitProbe.tryComplete(false));
                    probeReceived.future().onComplete(ar -> {
                        vertx.cancelTimer(timerId);
                        waitProbe.tryComplete(ar.succeeded() && Boolean.TRUE.equals(ar.result()));
                    });
                    return waitProbe.future();
                })
                .compose(brokerResponsive -> disconnectAll(List.of(publisher, burstSub, probeClient), stats)
                        .map(v -> {
                            long durationMs = Math.max(1L, System.currentTimeMillis() - startMs);
                            double throughput = (stats.getSentCount() * 1000.0) / durationMs;
                            Map<String, Object> details = new LinkedHashMap<>();
                            details.put("retainedBurstCount", burstCount);
                            details.put("streamBurstCount", burstCount);
                            details.put("payloadBytes", payloadSize);
                            details.put("brokerResponsiveAfterBurst", brokerResponsive);
                            return new BenchmarkStats.ScenarioReport(
                                    BenchmarkConfig.SCENARIO_BACKPRESSURE,
                                    durationMs,
                                    stats.getConnectedCount(),
                                    stats.getDisconnectedCount(),
                                    stats.getSentCount(),
                                    stats.getReceivedCount(),
                                    stats.getFailedCount(),
                                    throughput,
                                    stats.computeLatencySummary(),
                                    details);
                        }));
    }

    private Future<Void> publishSequentially(MqttClient client, String topic, int count, MqttQoS qos,
            int payloadBytes, boolean retain, BenchmarkStats stats) {
        Future<Void> chain = Future.succeededFuture();
        for (int i = 0; i < count; i++) {
            chain = chain.compose(v -> {
                Buffer payload = buildTimedPayload(payloadBytes);
                return client.publish(topic, payload, qos, false, retain)
                        .onSuccess(id -> stats.incrementSent())
                        .onFailure(err -> stats.incrementFailed())
                        .compose(id -> Future.<Void>succeededFuture(), err -> Future.succeededFuture());
            });
        }
        return chain;
    }

    private Future<Void> awaitDeliveries(Promise<Void> deliveryComplete, AtomicLong lastReceivedMs,
            boolean allowQuietDrain, int timeoutSeconds) {
        if (deliveryComplete.future().isComplete()) {
            return Future.succeededFuture();
        }
        Promise<Void> result = Promise.promise();
        long deadlineMs = System.currentTimeMillis() + (timeoutSeconds * 1000L);
        long pollTimer = vertx.setPeriodic(50L, id -> {
            long now = System.currentTimeMillis();
            if (deliveryComplete.future().isComplete() || now >= deadlineMs) {
                vertx.cancelTimer(id);
                result.tryComplete();
            } else if (allowQuietDrain && (now - lastReceivedMs.get()) >= 300L) {
                vertx.cancelTimer(id);
                result.tryComplete();
            }
        });
        deliveryComplete.future().onComplete(ar -> {
            vertx.cancelTimer(pollTimer);
            result.tryComplete();
        });
        return result.future();
    }

    private Future<Void> subscribeAndWait(MqttClient client, String topicFilter, int qos) {
        Promise<Void> subackPromise = Promise.promise();
        client.subscribeCompletionHandler(suback -> subackPromise.tryComplete());
        return client.subscribe(topicFilter, qos)
                .compose(packetId -> subackPromise.future());
    }

    private Future<Void> disconnectAll(List<MqttClient> clients, BenchmarkStats stats) {
        List<Future<Void>> futures = new ArrayList<>(clients.size());
        for (MqttClient client : clients) {
            if (client.isConnected()) {
                futures.add(client.disconnect()
                        .onSuccess(v -> stats.incrementDisconnected())
                        .recover(err -> Future.succeededFuture()));
            }
        }
        return Future.all(futures).mapEmpty();
    }

    private MqttClient createClient(BenchmarkConfig config, String clientId) {
        MqttClientOptions options = new MqttClientOptions()
                .setClientId(clientId)
                .setCleanSession(true)
                .setKeepAliveInterval(60)
                .setMaxInflightQueue(Math.max(1024, config.getMessagesPerClient() * 2))
                .setAutoKeepAlive(true);
        options.setConnectTimeout(Math.min(10000, config.getTimeoutSeconds() * 1000));
        if (config.getUsername() != null && !config.getUsername().isEmpty()) {
            options.setUsername(config.getUsername());
        }
        if (config.getPassword() != null && !config.getPassword().isEmpty()) {
            options.setPassword(config.getPassword());
        }
        if (config.isSsl()) {
            options.setSsl(true).setTrustAll(true);
        }
        return MqttClient.create(vertx, options);
    }

    private static BenchmarkConfig.Target targetForIndex(BenchmarkConfig config, int index) {
        List<BenchmarkConfig.Target> targets = config.getTargets();
        return targets.get(index % targets.size());
    }

    private static BenchmarkConfig.Target publisherTarget(BenchmarkConfig config, int index) {
        List<BenchmarkConfig.Target> targets = config.getTargets();
        if (targets.size() >= 2) {
            return targets.get(0);
        }
        return targets.get(index % targets.size());
    }

    private static BenchmarkConfig.Target subscriberTarget(BenchmarkConfig config, int index) {
        List<BenchmarkConfig.Target> targets = config.getTargets();
        if (targets.size() >= 2) {
            return targets.get(1 + (index % (targets.size() - 1)));
        }
        return targets.get(index % targets.size());
    }

    static Buffer buildTimedPayload(int payloadBytes) {
        int size = Math.max(16, payloadBytes);
        byte[] bytes = new byte[size];
        ByteBuffer.wrap(bytes).putLong(0, System.nanoTime());
        byte[] marker = "DYNAMQ".getBytes(StandardCharsets.UTF_8);
        System.arraycopy(marker, 0, bytes, 8, Math.min(marker.length, size - 8));
        return Buffer.buffer(bytes);
    }

    static long decodeTimestampNanos(Buffer payload) {
        if (payload == null || payload.length() < 8) {
            return -1L;
        }
        return payload.getLong(0);
    }

    private static String shortId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
