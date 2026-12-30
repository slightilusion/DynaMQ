package org.dynabot.mqtt.retry;

import io.netty.handler.codec.mqtt.MqttQoS;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import lombok.extern.slf4j.Slf4j;
import org.dynabot.config.AppConfig;
import org.dynabot.mqtt.delivery.OutboundMessageDelivery;
import org.dynabot.session.ClientSession;
import org.dynabot.session.SessionManager;

import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.Collections;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Scheduler for retrying unacknowledged QoS 1 and QoS 2 messages.
 * Periodically checks active sessions for messages that haven't been acknowledged
 * and resends PUBLISH (DUP=1) or PUBREL according to each message's DeliveryState.
 */
@Slf4j
public class MessageRetryScheduler {

    private final Vertx vertx;
    private final SessionManager sessionManager;
    private final Supplier<Collection<ClientSession>> activeSessionsSupplier;
    private final OutboundMessageDelivery outboundDelivery;
    private final long retryIntervalMs;
    private final int maxRetries;

    private Long timerId;
    private boolean running = false;

    public MessageRetryScheduler(Vertx vertx, SessionManager sessionManager, AppConfig config) {
        this(vertx, sessionManager, config, Collections::emptyList, null);
    }

    public MessageRetryScheduler(Vertx vertx, SessionManager sessionManager, AppConfig config,
            Supplier<Collection<ClientSession>> activeSessionsSupplier,
            OutboundMessageDelivery outboundDelivery) {
        this.vertx = vertx;
        this.sessionManager = sessionManager;
        this.activeSessionsSupplier = activeSessionsSupplier != null ? activeSessionsSupplier : Collections::emptyList;
        this.outboundDelivery = outboundDelivery;
        this.retryIntervalMs = Math.max(10L, config.getRetryIntervalMs());
        this.maxRetries = Math.max(0, config.getMaxRetries());
    }

    /**
     * Start the retry scheduler
     */
    public void start() {
        if (running) {
            log.warn("Message retry scheduler already running");
            return;
        }

        running = true;
        timerId = vertx.setPeriodic(retryIntervalMs, id -> processRetries());
        log.info("Message retry scheduler started with interval: {}ms, maxRetries: {}",
                retryIntervalMs, maxRetries);
    }

    /**
     * Stop the retry scheduler
     */
    public void stop() {
        if (!running) {
            return;
        }

        running = false;
        if (timerId != null) {
            vertx.cancelTimer(timerId);
            timerId = null;
        }
        log.info("Message retry scheduler stopped");
    }

    /**
     * Process all pending messages across active connected sessions and retry if needed.
     */
    public void processRetries() {
        Collection<ClientSession> sessions = activeSessionsSupplier.get();
        if (sessions == null || sessions.isEmpty()) {
            return;
        }

        log.trace("Processing retries for {} active sessions", sessions.size());
        for (ClientSession session : sessions) {
            processSessionRetries(session);
        }
    }

    /**
     * Process retries for a specific client session.
     */
    public void processSessionRetries(ClientSession session) {
        if (session == null || !session.isConnected()) {
            return;
        }
        session.ensureInitialized();

        Instant now = Instant.now();

        // Process QoS 1 pending messages
        for (Map.Entry<Integer, ClientSession.PendingMessage> entry : session.getPendingQoS1().entrySet()) {
            processPendingMessage(session, entry.getKey(), entry.getValue(), now, 1);
        }

        // Process QoS 2 pending messages
        for (Map.Entry<Integer, ClientSession.PendingMessage> entry : session.getPendingQoS2().entrySet()) {
            processPendingMessage(session, entry.getKey(), entry.getValue(), now, 2);
        }
    }

    private void processPendingMessage(ClientSession session, int messageId,
            ClientSession.PendingMessage pending, Instant now, int qos) {

        if (pending == null || pending.getSentAt() == null) {
            return;
        }

        Duration elapsed = Duration.between(pending.getSentAt(), now);

        // Check if retry is needed
        if (elapsed.toMillis() < retryIntervalMs) {
            return;
        }

        // Check max retries
        if (pending.getRetryCount() >= maxRetries) {
            log.warn("Max retries ({}) exceeded for message {} (state={}) to client {}, dropping message",
                    maxRetries, messageId, pending.getState(), session.getClientId());

            if (qos == 1) {
                session.getPendingQoS1().remove(messageId);
            } else {
                session.getPendingQoS2().remove(messageId);
            }

            if (!session.isCleanSession() && sessionManager != null) {
                sessionManager.removePendingMessage(session.getClientId(), qos, messageId)
                        .onFailure(err -> log.warn("Failed to remove expired pending message {} for {}: {}",
                                messageId, session.getClientId(), err.getMessage()));
            }

            if (outboundDelivery != null) {
                outboundDelivery.drainQueue(session);
            }
            return;
        }

        // Retry the message
        retryMessage(session, messageId, pending, qos);
    }

    private void retryMessage(ClientSession session, int messageId,
            ClientSession.PendingMessage pending, int qos) {

        if (session.getEndpoint() == null || !session.getEndpoint().isConnected()) {
            log.debug("Cannot retry message {} - client {} not connected",
                    messageId, session.getClientId());
            return;
        }
        if (outboundDelivery != null && outboundDelivery.isBackpressured(session)) {
            log.debug("Deferring retry of message {} - client {} is backpressured",
                    messageId, session.getClientId());
            return;
        }

        // Update retry info
        pending.setSentAt(Instant.now());
        pending.setRetryCount(pending.getRetryCount() + 1);

        session.runOnContext(() -> {
            if (session.getEndpoint() == null || !session.getEndpoint().isConnected()) {
                return;
            }
            if (pending.getState() == ClientSession.DeliveryState.PUBREC_RECEIVED) {
                // QoS 2 step 3: resend PUBREL until PUBCOMP is received
                session.getEndpoint().publishRelease(messageId);
                log.debug("Retried PUBREL for message {} to client {} (attempt {}/{})",
                        messageId, session.getClientId(), pending.getRetryCount(), maxRetries);
            } else {
                // WAIT_PUBACK or WAIT_PUBREC: resend PUBLISH with DUP=true
                byte[] payload = pending.getPayload() != null ? pending.getPayload() : new byte[0];
                session.getEndpoint().publish(
                        pending.getTopic(),
                        Buffer.buffer(payload),
                        MqttQoS.valueOf(qos),
                        true, // DUP flag for retransmission
                        pending.isRetain(),
                        messageId);
                log.debug("Retried QoS {} PUBLISH (DUP=1) for message {} to client {} (attempt {}/{})",
                        qos, messageId, session.getClientId(), pending.getRetryCount(), maxRetries);
            }
        });

        if (!session.isCleanSession() && sessionManager != null) {
            sessionManager.savePendingMessage(session.getClientId(), pending)
                    .onFailure(err -> log.warn("Failed to persist retried message {} for {}: {}",
                            messageId, session.getClientId(), err.getMessage()));
        }
    }

    /**
     * Schedule a retry for a newly sent message
     */
    public void scheduleRetry(ClientSession session, int messageId,
            String topic, byte[] payload, int qos) {

        ClientSession.DeliveryState state = qos == 1
                ? ClientSession.DeliveryState.WAIT_PUBACK
                : ClientSession.DeliveryState.WAIT_PUBREC;

        ClientSession.PendingMessage pending = ClientSession.PendingMessage.builder()
                .messageId(messageId)
                .topic(topic)
                .payload(payload)
                .qos(qos)
                .state(state)
                .sentAt(Instant.now())
                .retryCount(0)
                .sequence(session.nextSequence())
                .build();

        if (qos == 1) {
            session.getPendingQoS1().put(messageId, pending);
        } else if (qos == 2) {
            session.getPendingQoS2().put(messageId, pending);
        }

        log.trace("Scheduled retry for message {} to client {}", messageId, session.getClientId());
    }

    /**
     * Cancel a scheduled retry (called when ACK is received)
     */
    public void cancelRetry(ClientSession session, int messageId, int qos) {
        if (qos == 1) {
            session.getPendingQoS1().remove(messageId);
        } else if (qos == 2) {
            session.getPendingQoS2().remove(messageId);
        }
        log.trace("Cancelled retry for message {} from client {}", messageId, session.getClientId());
    }

    /**
     * Check if the scheduler is running
     */
    public boolean isRunning() {
        return running;
    }
}
