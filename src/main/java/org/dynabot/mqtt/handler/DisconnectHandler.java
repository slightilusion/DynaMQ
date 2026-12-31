package org.dynabot.mqtt.handler;

import io.netty.handler.codec.mqtt.MqttQoS;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;
import io.vertx.mqtt.MqttEndpoint;
import lombok.extern.slf4j.Slf4j;
import org.dynabot.metrics.MetricsVerticle;
import org.dynabot.session.ClientSession;
import org.dynabot.session.SessionManager;
import org.dynabot.subscription.SubscriptionManager;

/**
 * Handles MQTT disconnect (graceful and abnormal).
 */
@Slf4j
public class DisconnectHandler {

    private final Vertx vertx;
    private final SessionManager sessionManager;
    private final SubscriptionManager subscriptionManager;
    private final PublishHandler publishHandler;

    public DisconnectHandler(Vertx vertx, SessionManager sessionManager,
            SubscriptionManager subscriptionManager) {
        this(vertx, sessionManager, subscriptionManager, null);
    }

    public DisconnectHandler(Vertx vertx, SessionManager sessionManager,
            SubscriptionManager subscriptionManager, PublishHandler publishHandler) {
        this.vertx = vertx;
        this.sessionManager = sessionManager;
        this.subscriptionManager = subscriptionManager;
        this.publishHandler = publishHandler;
    }

    /**
     * Handle client disconnect
     * 
     * @param endpoint The MQTT endpoint
     * @param session  The client session
     * @param abnormal Whether this is an abnormal disconnect (connection lost)
     */
    public Future<Void> handle(MqttEndpoint endpoint, ClientSession session, boolean abnormal) {
        String clientId = session.getClientId();

        log.info("Client disconnected: {} (abnormal: {})", clientId, abnormal);

        return sessionManager.getSession(clientId)
                .compose(optCurrent -> {
                    if (optCurrent.isPresent()) {
                        ClientSession current = optCurrent.get();
                        if ((current.getEndpoint() != null && current.getEndpoint() != endpoint)
                                || (current != session && current.isConnected())) {
                            log.debug("Skipping disconnect cleanup for {}: superseded by newer connection", clientId);
                            return Future.succeededFuture();
                        }
                    }

                    // Handle Will message: publish on abnormal disconnect, clear on graceful disconnect
                    Future<Void> clearWillFuture = sessionManager.clearWillMessage(clientId, session.getConnectionId())
                            .recover(err -> {
                                log.warn("Failed to clear persisted Will for {}: {}", clientId, err.getMessage());
                                return Future.succeededFuture();
                            });
                    Future<Void> willFuture = Future.succeededFuture();
                    if (abnormal && session.getWillMessage() != null) {
                        ClientSession.WillMessage will = session.getWillMessage();
                        session.setWillMessage(null);
                        willFuture = publishWillMessage(session, will);
                    } else {
                        session.setWillMessage(null);
                    }

                    // Handle subscriptions and session cleanup
                    Future<Void> sessionFuture;
                    int removedSubscriptions;
                    if (session.isCleanSession()) {
                        // Clean session: remove both local and persisted Redis subscriptions and delete session
                        removedSubscriptions = subscriptionManager.removeAllSubscriptions(clientId);
                        sessionFuture = sessionManager.removeSession(clientId, true);
                    } else {
                        // Persistent session: remove only local in-memory routing entries while preserving
                        // dynamq:subscriptions:<clientId> in Redis, persist session state, and delete connection key
                        removedSubscriptions = subscriptionManager.removeLocalSubscriptions(clientId);
                        session.setEndpoint(null);
                        session.setContext(null);
                        sessionFuture = sessionManager.disconnectSession(session);
                    }
                    if (removedSubscriptions > 0) {
                        MetricsVerticle.decrementSubscriptions(removedSubscriptions);
                    }

                    return Future.all(clearWillFuture, willFuture, sessionFuture).mapEmpty();
                });
    }

    private Future<Void> publishWillMessage(ClientSession session, ClientSession.WillMessage will) {
        String willTopic = will.getTopic();
        if (!PublishHandler.isValidPublishTopic(willTopic)) {
            log.warn("Dropping Will message with invalid topic '{}' for client {}",
                    willTopic, session.getClientId());
            return Future.succeededFuture();
        }

        log.info("Publishing Will message for {}: topic={}, qos={}, retain={}",
                session.getClientId(), willTopic, will.getQos(), will.isRetain());

        if (publishHandler == null) {
            log.warn("PublishHandler not configured; publishing Will message via Event Bus for {}",
                    session.getClientId());
            vertx.eventBus().publish("mqtt.will.publish", new JsonObject()
                    .put("clientId", session.getClientId())
                    .put("topic", will.getTopic())
                    .put("payload", will.getPayload())
                    .put("qos", will.getQos())
                    .put("retain", will.isRetain()));
            return Future.succeededFuture();
        }

        Buffer payload = will.getPayload() != null ? Buffer.buffer(will.getPayload()) : Buffer.buffer();
        MqttQoS qos = MqttQoS.valueOf(will.getQos());
        return publishHandler.publishInternal(session.getClientId(), will.getTopic(), payload, qos, will.isRetain())
                .onFailure(err -> log.error("Failed to publish Will message for {}: {}",
                        session.getClientId(), err.getMessage()));
    }
}
