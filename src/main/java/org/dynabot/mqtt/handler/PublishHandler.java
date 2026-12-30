package org.dynabot.mqtt.handler;

import io.netty.handler.codec.mqtt.MqttQoS;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.mqtt.MqttEndpoint;
import io.vertx.mqtt.messages.MqttPublishMessage;
import lombok.extern.slf4j.Slf4j;
import org.dynabot.acl.AclProvider;
import org.dynabot.cluster.ClusterMessageRouter;
import org.dynabot.config.AppConfig;
import org.dynabot.kafka.KafkaPublisher;
import org.dynabot.metrics.MetricsVerticle;
import org.dynabot.mqtt.delivery.OutboundMessageDelivery;
import org.dynabot.retain.RetainMessageStore;
import org.dynabot.session.ClientSession;
import org.dynabot.session.OfflineMessage;
import org.dynabot.session.OfflineMessageStore;
import org.dynabot.session.SessionManager;
import org.dynabot.subscription.SubscriptionManager;

import org.dynabot.routing.RouteManager;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Handles MQTT PUBLISH messages.
 * Routes messages to subscribers and publishes to Kafka.
 */
@Slf4j
public class PublishHandler {

    private final SessionManager sessionManager;
    private final SubscriptionManager subscriptionManager;
    private final KafkaPublisher kafkaPublisher;
    private final RetainMessageStore retainMessageStore;
    private final ClusterMessageRouter clusterRouter;
    private final AclProvider aclProvider;
    private final OutboundMessageDelivery outboundDelivery;
    private final OfflineMessageStore offlineMessageStore;

    public PublishHandler(Vertx vertx, SessionManager sessionManager,
            SubscriptionManager subscriptionManager, AppConfig config,
            RetainMessageStore retainMessageStore, ClusterMessageRouter clusterRouter,
            AclProvider aclProvider, RouteManager routeManager) {
        this(vertx, sessionManager, subscriptionManager, config, retainMessageStore,
                clusterRouter, aclProvider, routeManager,
                new OutboundMessageDelivery(sessionManager, config), null);
    }

    public PublishHandler(Vertx vertx, SessionManager sessionManager,
            SubscriptionManager subscriptionManager, AppConfig config,
            RetainMessageStore retainMessageStore, ClusterMessageRouter clusterRouter,
            AclProvider aclProvider, RouteManager routeManager,
            OutboundMessageDelivery outboundDelivery) {
        this(vertx, sessionManager, subscriptionManager, config, retainMessageStore,
                clusterRouter, aclProvider, routeManager, outboundDelivery, null);
    }

    public PublishHandler(Vertx vertx, SessionManager sessionManager,
            SubscriptionManager subscriptionManager, AppConfig config,
            RetainMessageStore retainMessageStore, ClusterMessageRouter clusterRouter,
            AclProvider aclProvider, RouteManager routeManager,
            OfflineMessageStore offlineMessageStore) {
        this(vertx, sessionManager, subscriptionManager, config, retainMessageStore,
                clusterRouter, aclProvider, routeManager,
                new OutboundMessageDelivery(sessionManager, config), offlineMessageStore);
    }

    public PublishHandler(Vertx vertx, SessionManager sessionManager,
            SubscriptionManager subscriptionManager, AppConfig config,
            RetainMessageStore retainMessageStore, ClusterMessageRouter clusterRouter,
            AclProvider aclProvider, RouteManager routeManager,
            OutboundMessageDelivery outboundDelivery,
            OfflineMessageStore offlineMessageStore) {
        this(sessionManager, subscriptionManager, retainMessageStore, clusterRouter, aclProvider,
                outboundDelivery != null ? outboundDelivery : new OutboundMessageDelivery(sessionManager, config),
                offlineMessageStore,
                config.isKafkaEnabled() ? new KafkaPublisher(vertx, config, routeManager) : null);
    }

    public PublishHandler(SessionManager sessionManager,
            SubscriptionManager subscriptionManager,
            RetainMessageStore retainMessageStore, ClusterMessageRouter clusterRouter,
            AclProvider aclProvider, OutboundMessageDelivery outboundDelivery,
            KafkaPublisher kafkaPublisher) {
        this(sessionManager, subscriptionManager, retainMessageStore, clusterRouter, aclProvider,
                outboundDelivery, null, kafkaPublisher);
    }

    public PublishHandler(SessionManager sessionManager,
            SubscriptionManager subscriptionManager,
            RetainMessageStore retainMessageStore, ClusterMessageRouter clusterRouter,
            AclProvider aclProvider, OutboundMessageDelivery outboundDelivery,
            OfflineMessageStore offlineMessageStore,
            KafkaPublisher kafkaPublisher) {
        this.sessionManager = sessionManager;
        this.subscriptionManager = subscriptionManager;
        this.retainMessageStore = retainMessageStore;
        this.clusterRouter = clusterRouter;
        this.aclProvider = aclProvider;
        this.outboundDelivery = outboundDelivery;
        this.offlineMessageStore = offlineMessageStore;
        this.kafkaPublisher = kafkaPublisher;
    }

    /**
     * Handle a PUBLISH message
     */
    public Future<Void> handle(MqttEndpoint endpoint, ClientSession session, MqttPublishMessage message) {
        long startNanos = System.nanoTime();
        String topic = message.topicName();
        if (!isValidPublishTopic(topic)) {
            log.warn("Invalid PUBLISH topic: client={}, topic={}", session.getClientId(), topic);
            if (endpoint != null) {
                endpoint.close();
            }
            return Future.succeededFuture();
        }

        Buffer payload = message.payload();
        MqttQoS qos = message.qosLevel();
        boolean retain = message.isRetain();
        int messageId = message.messageId();

        log.debug("PUBLISH: client={}, topic={}, qos={}, retain={}, size={}",
                session.getClientId(), topic, qos, retain, payload != null ? payload.length() : 0);

        session.touch();

        // Check ACL permission for publish
        return aclProvider.checkPermission(session.getClientId(), session.getUsername(),
                AclProvider.ACTION_PUBLISH, topic)
                .compose(allowed -> {
                    if (!allowed) {
                        log.warn("ACL denied PUBLISH: client={}, topic={}", session.getClientId(), topic);
                        // For QoS > 0, we still need to acknowledge but don't process
                        handleQoSAck(endpoint, qos, messageId);
                        return Future.succeededFuture();
                    }

                    // Deduplicate inbound QoS 2 packets before routing (MQTT 3.1.1 Section 4.3.3)
                    if (qos == MqttQoS.EXACTLY_ONCE) {
                        boolean isNew = session.addInboundQoS2(messageId);
                        if (!isNew) {
                            log.debug("Duplicate inbound QoS 2 PUBLISH from {}: messageId={}, sending PUBREC only",
                                    session.getClientId(), messageId);
                            endpoint.publishReceived(messageId);
                            return Future.succeededFuture();
                        }
                        if (!session.isCleanSession()) {
                            sessionManager.saveInboundQoS2(session.getClientId(), messageId)
                                    .onFailure(err -> log.warn("Failed to persist inbound QoS 2 ID {} for {}: {}",
                                            messageId, session.getClientId(), err.getMessage()));
                        }
                    }

                    // Handle QoS acknowledgments
                    handleQoSAck(endpoint, qos, messageId);

                    return publishInternal(session.getClientId(), topic, payload, qos, retain);
                })
                .onComplete(ar -> MetricsVerticle.recordPublishLatency(System.nanoTime() - startNanos));
    }

    /**
     * Shared internal publish path used by both client PUBLISH frames and Last Will delivery.
     * Routes to local subscribers, broadcasts to cluster, forwards to Kafka, updates retained store,
     * and enqueues QoS 1/2 messages for disconnected persistent subscribers.
     */
    public Future<Void> publishInternal(String publisherClientId, String topic,
            Buffer payload, MqttQoS qos, boolean retain) {
        Buffer safePayload = payload != null ? payload : Buffer.buffer();
        MqttQoS safeQos = qos != null ? qos : MqttQoS.AT_MOST_ONCE;

        // Route to local subscribers
        Future<Void> routeFuture = routeToLocalSubscribers(publisherClientId, topic, safePayload, safeQos);

        // Broadcast to cluster
        Future<Void> broadcastFuture = clusterRouter != null
                ? clusterRouter.broadcastToCluster(topic, safePayload.getBytes(), safeQos.value(), retain,
                        publisherClientId)
                : Future.succeededFuture();

        // Publish to Kafka
        Future<Void> kafkaFuture = publishToKafka(publisherClientId, topic, safePayload, safeQos);

        // Handle retain message
        Future<Void> retainFuture = retain ? handleRetainMessage(topic, safePayload, safeQos)
                : Future.succeededFuture();

        // Enqueue QoS 1/2 messages for disconnected persistent subscribers
        Future<Void> offlineFuture = (safeQos.value() > 0 && offlineMessageStore != null)
                ? enqueueForOfflineSubscribers(topic, safePayload, safeQos, retain)
                : Future.succeededFuture();

        return Future.all(routeFuture, broadcastFuture, kafkaFuture, retainFuture, offlineFuture).mapEmpty();
    }

    private Future<Void> enqueueForOfflineSubscribers(String topic, Buffer payload, MqttQoS qos, boolean retain) {
        return subscriptionManager.findPersistedMatchingSubscribers(topic)
                .compose(persistedSubscribers -> {
                    if (persistedSubscribers == null || persistedSubscribers.isEmpty()) {
                        return Future.succeededFuture();
                    }

                    List<Future<Void>> enqueueFutures = new ArrayList<>();
                    for (Map.Entry<String, Integer> entry : persistedSubscribers.entrySet()) {
                        String subscriberClientId = entry.getKey();
                        int effectiveQos = Math.min(qos.value(), entry.getValue());
                        if (effectiveQos <= 0) {
                            continue;
                        }

                        Future<Void> f = sessionManager.isClientConnected(subscriberClientId)
                                .compose(connected -> {
                                    if (Boolean.TRUE.equals(connected)) {
                                        return Future.succeededFuture();
                                    }
                                    return sessionManager.getSession(subscriberClientId)
                                            .compose(optSession -> {
                                                if (optSession.isEmpty() || optSession.get().isCleanSession()) {
                                                    return Future.succeededFuture();
                                                }
                                                OfflineMessage offlineMsg = OfflineMessage.builder()
                                                        .topic(topic)
                                                        .payload(payload.getBytes())
                                                        .qos(effectiveQos)
                                                        .retain(retain)
                                                        .timestamp(System.currentTimeMillis())
                                                        .build();
                                                return offlineMessageStore.enqueue(subscriberClientId, offlineMsg);
                                            });
                                })
                                .recover(err -> {
                                    log.warn("Failed to enqueue offline message for {}: {}",
                                            subscriberClientId, err.getMessage());
                                    return Future.<Void>succeededFuture();
                                });
                        enqueueFutures.add(f);
                    }

                    if (enqueueFutures.isEmpty()) {
                        return Future.<Void>succeededFuture();
                    }
                    return Future.all(enqueueFutures).<Void>mapEmpty();
                })
                .recover(err -> {
                    log.warn("Failed to lookup offline subscribers for topic {}: {}", topic, err.getMessage());
                    return Future.<Void>succeededFuture();
                });
    }

    private void handleQoSAck(MqttEndpoint endpoint, MqttQoS qos, int messageId) {
        switch (qos) {
            case AT_LEAST_ONCE: // QoS 1
                endpoint.publishAcknowledge(messageId);
                break;
            case EXACTLY_ONCE: // QoS 2
                endpoint.publishReceived(messageId);
                break;
            default:
                // QoS 0 - no acknowledgment
                break;
        }
    }

    private Future<Void> routeToLocalSubscribers(String publisherClientId, String topic,
            Buffer payload, MqttQoS qos) {
        Map<String, Integer> subscribers = subscriptionManager.findMatchingSubscribers(topic);

        if (subscribers.isEmpty()) {
            log.trace("No subscribers for topic: {}", topic);
            return Future.succeededFuture();
        }

        log.debug("Routing to {} local subscribers for topic: {}", subscribers.size(), topic);

        // Route to each subscriber
        for (Map.Entry<String, Integer> entry : subscribers.entrySet()) {
            String subscriberClientId = entry.getKey();
            if (subscriberClientId.equals(publisherClientId)) {
                // MQTT standard: publishers can receive their own messages if subscribed
            }
            int subscriberQos = entry.getValue();
            int effectiveQos = Math.min(qos.value(), subscriberQos);

            deliverToLocalSubscriber(subscriberClientId, topic, payload, effectiveQos);
        }

        return Future.succeededFuture();
    }

    private void deliverToLocalSubscriber(String clientId, String topic, Buffer payload, int qos) {
        sessionManager.getSession(clientId)
                .onSuccess(optSession -> {
                    if (optSession.isPresent()) {
                        ClientSession session = optSession.get();
                        aclProvider.checkPermission(session.getClientId(), session.getUsername(),
                                        AclProvider.ACTION_SUBSCRIBE, topic)
                                .onSuccess(allowed -> {
                                    if (!Boolean.TRUE.equals(allowed)) {
                                        log.debug("ACL denied delivery to local {}: topic={}", clientId, topic);
                                        return;
                                    }
                                    // MQTT 3.1.1 Section 3.3.1.3: live forwarded messages must always have retain=false
                                    session.runOnContext(() -> {
                                        outboundDelivery.deliver(session, topic, payload, qos, false);
                                        if (session.getEndpoint() != null && session.getEndpoint().isConnected()) {
                                            MetricsVerticle.incrementMessagesSent();
                                        }
                                    });
                                    log.trace("Delivered to local {}: topic={}, qos={}", clientId, topic, qos);
                                })
                                .onFailure(err -> log.warn("ACL check failed during delivery to {}: {}",
                                        clientId, err.getMessage()));
                    }
                })
                .onFailure(err -> log.warn("Failed to deliver to {}: {}", clientId, err.getMessage()));
    }

    private Future<Void> publishToKafka(String clientId, String topic, Buffer payload, MqttQoS qos) {
        if (kafkaPublisher == null) {
            return Future.succeededFuture();
        }

        return kafkaPublisher.publish(clientId, topic, payload);
    }

    private Future<Void> handleRetainMessage(String topic, Buffer payload, MqttQoS qos) {
        if (retainMessageStore == null) {
            log.debug("Retain message store not available, skipping retain for topic: {}", topic);
            return Future.succeededFuture();
        }

        // Empty payload means clear the retained message
        if (payload == null || payload.length() == 0) {
            log.debug("Clearing retain message for topic: {}", topic);
            return retainMessageStore.remove(topic);
        }

        log.debug("Storing retain message for topic: {}, qos: {}, size: {}",
                topic, qos.value(), payload.length());
        return retainMessageStore.store(topic, payload, qos.value());
    }

    /**
     * Validate PUBLISH topic name according to MQTT 3.1.1 Section 4.7.
     * Topic names must be non-empty and must not contain '+', '#', or U+0000.
     */
    static boolean isValidPublishTopic(String topic) {
        if (topic == null || topic.isEmpty()) {
            return false;
        }
        return topic.indexOf('+') == -1
                && topic.indexOf('#') == -1
                && topic.indexOf('\u0000') == -1;
    }

    /**
     * Close the Kafka publisher for resource cleanup.
     */
    public Future<Void> closeKafkaPublisher() {
        if (kafkaPublisher != null) {
            return kafkaPublisher.close()
                    .onComplete(ar -> log.info("Kafka publisher closed"));
        }
        return Future.succeededFuture();
    }
}
