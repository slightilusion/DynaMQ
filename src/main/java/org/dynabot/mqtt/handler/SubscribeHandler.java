package org.dynabot.mqtt.handler;

import io.netty.handler.codec.mqtt.MqttQoS;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.mqtt.MqttEndpoint;
import io.vertx.mqtt.MqttTopicSubscription;
import io.vertx.mqtt.messages.MqttSubscribeMessage;
import io.vertx.mqtt.messages.MqttUnsubscribeMessage;
import lombok.extern.slf4j.Slf4j;
import org.dynabot.acl.AclProvider;
import org.dynabot.metrics.MetricsVerticle;
import org.dynabot.mqtt.delivery.OutboundMessageDelivery;
import org.dynabot.retain.RetainMessageStore;
import org.dynabot.retain.RetainedMessage;
import org.dynabot.session.ClientSession;
import org.dynabot.session.SessionManager;
import org.dynabot.subscription.SharedSubscription;
import org.dynabot.subscription.SubscriptionManager;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Handles MQTT SUBSCRIBE and UNSUBSCRIBE messages.
 */
@Slf4j
public class SubscribeHandler {

    private final Vertx vertx;
    private final SessionManager sessionManager;
    private final SubscriptionManager subscriptionManager;
    private final RetainMessageStore retainMessageStore;
    private final AclProvider aclProvider;
    private final OutboundMessageDelivery outboundDelivery;

    public SubscribeHandler(Vertx vertx, SessionManager sessionManager,
            SubscriptionManager subscriptionManager, RetainMessageStore retainMessageStore,
            AclProvider aclProvider) {
        this(vertx, sessionManager, subscriptionManager, retainMessageStore, aclProvider,
                new OutboundMessageDelivery(sessionManager, 20, 1000));
    }

    public SubscribeHandler(Vertx vertx, SessionManager sessionManager,
            SubscriptionManager subscriptionManager, RetainMessageStore retainMessageStore,
            AclProvider aclProvider, OutboundMessageDelivery outboundDelivery) {
        this.vertx = vertx;
        this.sessionManager = sessionManager;
        this.subscriptionManager = subscriptionManager;
        this.retainMessageStore = retainMessageStore;
        this.aclProvider = aclProvider;
        this.outboundDelivery = outboundDelivery;
    }

    /**
     * Handle SUBSCRIBE message
     */
    public Future<Void> handle(MqttEndpoint endpoint, ClientSession session, MqttSubscribeMessage message) {
        List<MqttTopicSubscription> subscriptions = message.topicSubscriptions();
        List<MqttQoS> grantedQosLevels = new ArrayList<>();
        List<String> successfulTopicFilters = new ArrayList<>();

        // Process subscriptions sequentially to handle ACL checks
        return processSubscriptions(endpoint, session, subscriptions, 0, grantedQosLevels, successfulTopicFilters)
                .compose(v -> {
                    // Update metrics
                    if (!successfulTopicFilters.isEmpty()) {
                        MetricsVerticle.incrementSubscriptions(successfulTopicFilters.size());
                    }

                    // Send SUBACK
                    endpoint.subscribeAcknowledge(message.messageId(), grantedQosLevels);

                    // Send retained messages for successful non-shared subscriptions
                    // (MQTT 5.0 Section 4.8.2: never send retained messages for shared subscriptions)
                    for (String topicFilter : successfulTopicFilters) {
                        if (!SharedSubscription.isSharedFilter(topicFilter)) {
                            sendRetainedMessages(endpoint, session, topicFilter);
                        }
                    }

                    // Update session
                    return sessionManager.updateSession(session);
                });
    }

    private Future<Void> processSubscriptions(MqttEndpoint endpoint, ClientSession session,
            List<MqttTopicSubscription> subscriptions, int index,
            List<MqttQoS> grantedQosLevels, List<String> successfulTopicFilters) {

        if (index >= subscriptions.size()) {
            return Future.succeededFuture();
        }

        MqttTopicSubscription subscription = subscriptions.get(index);
        String topicFilter = subscription.topicName();
        MqttQoS requestedQos = subscription.qualityOfService();

        // Validate topic filter (including $share/{group}/{filter} syntax)
        if (!isValidTopicFilter(topicFilter)) {
            log.warn("Invalid topic filter from {}: {}", session.getClientId(), topicFilter);
            MetricsVerticle.incrementRejectedSubscriptions();
            grantedQosLevels.add(MqttQoS.FAILURE);
            return processSubscriptions(endpoint, session, subscriptions, index + 1, grantedQosLevels,
                    successfulTopicFilters);
        }

        // For shared subscriptions, check ACL against the underlying topic filter
        String aclTopicFilter = SharedSubscription.parse(topicFilter)
                .map(SharedSubscription::getTopicFilter)
                .orElse(topicFilter);

        // Check ACL permission for subscribe
        return aclProvider.checkPermission(session.getClientId(), session.getUsername(),
                AclProvider.ACTION_SUBSCRIBE, aclTopicFilter)
                .compose(allowed -> {
                    if (!allowed) {
                        log.warn("ACL denied SUBSCRIBE: client={}, topic={}", session.getClientId(), topicFilter);
                        MetricsVerticle.incrementRejectedSubscriptions();
                        grantedQosLevels.add(MqttQoS.FAILURE);
                    } else {
                        MqttQoS grantedQos = requestedQos;
                        if (!subscriptionManager.tryAddSubscription(
                                session.getClientId(), topicFilter, grantedQos.value())) {
                            log.warn("Subscription cap exceeded for client {} on topic={} (max={})",
                                    session.getClientId(), topicFilter,
                                    subscriptionManager.getMaxSubscriptionsPerClient());
                            MetricsVerticle.incrementRejectedSubscriptions();
                            grantedQosLevels.add(MqttQoS.FAILURE);
                        } else {
                            grantedQosLevels.add(grantedQos);
                            session.addSubscription(topicFilter, grantedQos.value());
                            successfulTopicFilters.add(topicFilter);

                            log.debug("Subscription added: client={}, topic={}, qos={}",
                                    session.getClientId(), topicFilter, grantedQos);
                        }
                    }
                    return processSubscriptions(endpoint, session, subscriptions, index + 1, grantedQosLevels,
                            successfulTopicFilters);
                });
    }

    /**
     * Send retained messages matching the topic filter to the subscriber
     */
    private void sendRetainedMessages(MqttEndpoint endpoint, ClientSession session, String topicFilter) {
        if (retainMessageStore == null) {
            return;
        }

        retainMessageStore.getMatching(topicFilter)
                .onSuccess(retainedMessages -> {
                    for (RetainedMessage retained : retainedMessages) {
                        aclProvider.checkPermission(session.getClientId(), session.getUsername(),
                                        AclProvider.ACTION_SUBSCRIBE, retained.getTopic())
                                .onSuccess(allowed -> {
                                    if (!Boolean.TRUE.equals(allowed)) {
                                        log.debug("ACL denied retained message delivery to {}: topic={}",
                                                session.getClientId(), retained.getTopic());
                                        return;
                                    }
                                    if (!endpoint.isConnected()) {
                                        return;
                                    }

                                    // Calculate effective QoS
                                    Integer subscriberQos = session.getSubscriptions().get(topicFilter);
                                    int effectiveQos = subscriberQos != null
                                            ? Math.min(retained.getQos(), subscriberQos)
                                            : retained.getQos();

                                    // Deliver retained message via shared QoS delivery helper with retain=true
                                    outboundDelivery.deliver(
                                            session,
                                            retained.getTopic(),
                                            retained.getPayloadAsBuffer(),
                                            effectiveQos,
                                            true);

                                    log.debug("Sent retained message to {}: topic={}, qos={}",
                                            session.getClientId(), retained.getTopic(), effectiveQos);
                                })
                                .onFailure(err -> log.warn("ACL check failed for retained message to {}: {}",
                                        session.getClientId(), err.getMessage()));
                    }
                })
                .onFailure(err -> log.error("Failed to get retained messages for filter {}: {}",
                        topicFilter, err.getMessage()));
    }

    /**
     * Handle UNSUBSCRIBE message
     */
    public Future<Void> handleUnsubscribe(MqttEndpoint endpoint, ClientSession session,
            MqttUnsubscribeMessage message) {
        int removedCount = 0;
        for (String topicFilter : message.topics()) {
            boolean removedFromManager = subscriptionManager.removeSubscription(session.getClientId(), topicFilter);
            boolean removedFromSession = session.removeSubscription(topicFilter);
            if (removedFromManager || removedFromSession) {
                removedCount++;
            }

            log.debug("Subscription removed: client={}, topic={}", session.getClientId(), topicFilter);
        }

        if (removedCount > 0) {
            MetricsVerticle.decrementSubscriptions(removedCount);
        }

        // Send UNSUBACK
        endpoint.unsubscribeAcknowledge(message.messageId());

        // Update session
        return sessionManager.updateSession(session);
    }

    /**
     * Validate topic filter (standard MQTT 3.1.1 filter or MQTT 5.0 {@code $share/{group}/{filter}}).
     */
    boolean isValidTopicFilter(String topicFilter) {
        if (SharedSubscription.isSharedFilter(topicFilter)) {
            Optional<SharedSubscription> parsed = SharedSubscription.parse(topicFilter);
            return parsed.isPresent();
        }
        return SharedSubscription.isValidStandardTopicFilter(topicFilter);
    }
}
