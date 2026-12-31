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
                            handleQoSAck(endpoint, qos, messageId);
                            return Future.succeededFuture();
                        }
                        Future<Void> persistQoS2Future = !session.isCleanSession()
                                ? sessionManager.saveInboundQoS2(session.getClientId(), messageId)
                                        .recover(err -> {
                                            log.warn("Failed to persist inbound QoS 2 ID {} for {}: {}",
                                                    messageId, session.getClientId(), err.getMessage());
                                            session.removeInboundQoS2(messageId);
                                            return Future.failedFuture(err);
                                        })
                                : Future.succeededFuture();

                        return persistQoS2Future
                                .compose(v -> publishInternal(session.getClientId(), topic, payload, qos, retain)
                                        .recover(err -> {
                                            session.removeInboundQoS2(messageId);
                                            if (!session.isCleanSession()) {
                                                sessionManager.removeInboundQoS2(session.getClientId(), messageId)
                                                        .onFailure(removeErr -> log.warn(
                                                                "Failed to roll back persisted inbound QoS 2 ID {} for {}: {}",
                                                                messageId, session.getClientId(),
                                                                removeErr.getMessage()));
                                            }
                                            return Future.failedFuture(err);
                                        }))
                                .map(v -> {
                                    handleQoSAck(endpoint, qos, messageId);
                                    return (Void) null;
                                });
                    }

                    return publishInternal(session.getClientId(), topic, payload, qos, retain)
                            .map(v -> {
                                handleQoSAck(endpoint, qos, messageId);
                                return (Void) null;
                            });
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
                ? enqueueForOfflineSubscribers(topic, safePayload, safeQos)
                : Future.succeededFuture();

        return Future.all(routeFuture, broadcastFuture, kafkaFuture, retainFuture, offlineFuture).mapEmpty();
    }

    private Future<Void> enqueueForOfflineSubscribers(String topic, Buffer payload, MqttQoS qos) {
        return subscriptionManager.findPersistedMatchingSubscribers(topic)
                .onFailure(err -> log.warn("Failed to lookup offline subscribers for topic {}: {}",
                        topic, err.getMessage()))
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
                                                // MQTT 3.1.1 Section 3.3.1.3: queued subscription deliveries must have retain=false
                                                OfflineMessage offlineMsg = OfflineMessage.builder()
                                                        .topic(topic)
                                                        .payload(payload.getBytes())
                                                        .qos(effectiveQos)
                                                        .retain(false)
                                                        .timestamp(System.currentTimeMillis())
                                                        .build();
                                                return offlineMessageStore.enqueue(subscriberClientId, offlineMsg);
                                            });
                                })
                                .onFailure(err -> log.warn("Failed to enqueue offline message for {}: {}",
                                        subscriberClientId, err.getMessage()));
                        enqueueFutures.add(f);
                    }

                    if (enqueueFutures.isEmpty()) {
                        return Future.<Void>succeededFuture();
                    }
                    return Future.all(enqueueFutures).<Void>mapEmpty();
                });
    }

    private void handleQoSAck(MqttEndpoint endpoint, MqttQoS qos, int messageId) {
        if (endpoint == null || !endpoint.isConnected()) {
            if (qos == MqttQoS.AT_LEAST_ONCE || qos == MqttQoS.EXACTLY_ONCE) {
                log.debug("Skipping {} ack for messageId={} because endpoint is disconnected", qos, messageId);
            }
            return;
        }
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

        List<Future<Void>> deliveryFutures = new ArrayList<>(subscribers.size());
        // Route to each subscriber
        for (Map.Entry<String, Integer> entry : subscribers.entrySet()) {
            String subscriberClientId = entry.getKey();
            if (subscriberClientId.equals(publisherClientId)) {
                // MQTT standard: publishers can receive their own messages if subscribed
            }
            int subscriberQos = entry.getValue();
            int effectiveQos = Math.min(qos.value(), subscriberQos);

            deliveryFutures.add(deliverToLocalSubscriber(subscriberClientId, topic, payload, effectiveQos));
        }

        return Future.all(deliveryFutures).mapEmpty();
    }

    private Future<Void> deliverToLocalSubscriber(String clientId, String topic, Buffer payload, int qos) {
        return sessionManager.getSession(clientId)
                .onFailure(err -> log.warn("Failed to deliver to {}: {}", clientId, err.getMessage()))
                .compose(optSession -> {
                    if (optSession.isEmpty()) {
                        return Future.<Void>succeededFuture();
                    }
                    ClientSession session = optSession.get();
                    return aclProvider.checkPermission(session.getClientId(), session.getUsername(),
                                    AclProvider.ACTION_SUBSCRIBE, topic)
                            .onFailure(err -> log.warn("ACL check failed during delivery to {}: {}",
                                    clientId, err.getMessage()))
                            .map(allowed -> {
                                if (!Boolean.TRUE.equals(allowed)) {
                                    log.debug("ACL denied delivery to local {}: topic={}", clientId, topic);
                                    return (Void) null;
                                }
                                // MQTT 3.1.1 Section 3.3.1.3: live forwarded messages must always have retain=false
                                session.runOnContext(() ->
                                        outboundDelivery.deliver(session, topic, payload, qos, false,
                                                MetricsVerticle::incrementMessagesSent));
                                log.trace("Delivered to local {}: topic={}, qos={}", clientId, topic, qos);
                                return (Void) null;
                            });
                });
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
    public static boolean isValidPublishTopic(String topic) {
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
