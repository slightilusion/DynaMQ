package org.dynabot.mqtt.delivery;

import io.netty.handler.codec.mqtt.MqttQoS;
import io.vertx.core.Future;
import io.vertx.core.buffer.Buffer;
import io.vertx.mqtt.MqttEndpoint;
import lombok.extern.slf4j.Slf4j;
import org.dynabot.config.AppConfig;
import org.dynabot.metrics.MetricsVerticle;
import org.dynabot.session.ClientSession;
import org.dynabot.session.SessionManager;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Shared outbound MQTT delivery guard.
 * Enforces per-endpoint write-queue high-water marks, per-session inflight windows
 * and bounded queues, deterministic overflow handling (drop QoS 0 / disconnect
 * chronically stalled clients), async persistent-session inflight storage, and
 * ordered reconnect replay.
 */
@Slf4j
public class OutboundMessageDelivery {

    public static final int DEFAULT_WRITE_QUEUE_HIGH_WATER_MARK = 256;
    public static final int DEFAULT_BACKPRESSURE_DISCONNECT_THRESHOLD = 100;

    private final SessionManager sessionManager;
    private final int maxInflightMessages;
    private final int maxQueuedMessages;
    private final int writeQueueHighWaterMark;
    private final int writeQueueLowWaterMark;
    private final int backpressureDisconnectThreshold;
    private final AtomicBoolean draining = new AtomicBoolean(false);

    public OutboundMessageDelivery(SessionManager sessionManager, AppConfig config) {
        this(sessionManager,
                config.getMaxInflightMessages(),
                config.getMaxQueuedMessages(),
                config.getOutboundWriteQueueHighWaterMark(),
                config.getBackpressureDisconnectThreshold());
    }

    public OutboundMessageDelivery(SessionManager sessionManager, int maxInflightMessages, int maxQueuedMessages) {
        this(sessionManager, maxInflightMessages, maxQueuedMessages,
                DEFAULT_WRITE_QUEUE_HIGH_WATER_MARK, DEFAULT_BACKPRESSURE_DISCONNECT_THRESHOLD);
    }

    public OutboundMessageDelivery(SessionManager sessionManager, int maxInflightMessages, int maxQueuedMessages,
            int writeQueueHighWaterMark, int backpressureDisconnectThreshold) {
        this.sessionManager = sessionManager;
        this.maxInflightMessages = Math.max(1, maxInflightMessages);
        this.maxQueuedMessages = Math.max(1, maxQueuedMessages);
        this.writeQueueHighWaterMark = Math.max(1, writeQueueHighWaterMark);
        this.writeQueueLowWaterMark = Math.max(1, this.writeQueueHighWaterMark / 2);
        this.backpressureDisconnectThreshold = Math.max(0, backpressureDisconnectThreshold);
    }

    /**
     * Check whether the session's outbound write queue is at or above the high-water mark.
     */
    public boolean isBackpressured(ClientSession session) {
        if (session == null) {
            return false;
        }
        session.ensureInitialized();
        return session.getPendingOutboundWrites().get() >= writeQueueHighWaterMark;
    }

    /**
     * Deliver a message to a target client session.
     *
     * @param session Target client session
     * @param topic   MQTT topic
     * @param payload Message payload
     * @param qos     Effective QoS (0, 1, or 2)
     * @param retain  Retain flag (must be false for live deliveries, true for retained deliveries on subscribe)
     * @return true if the message was written or queued; false if dropped due to backpressure or full queue
     */
    public boolean deliver(ClientSession session, String topic, Buffer payload, int qos, boolean retain) {
        return deliver(session, topic, payload, qos, retain, null);
    }

    /**
     * Deliver a message to a target client session, invoking {@code onAccepted} strictly before
     * writing to the network endpoint (or immediately upon queueing) so outbound counters are
     * visible before any subscriber can observe the delivered frame.
     *
     * @param session    Target client session
     * @param topic      MQTT topic
     * @param payload    Message payload
     * @param qos        Effective QoS (0, 1, or 2)
     * @param retain     Retain flag (must be false for live deliveries, true for retained deliveries on subscribe)
     * @param onAccepted Optional callback invoked when the message is accepted for delivery/queueing
     * @return true if the message was written or queued; false if dropped due to backpressure or full queue
     */
    public boolean deliver(ClientSession session, String topic, Buffer payload, int qos, boolean retain,
            Runnable onAccepted) {
        if (session == null || topic == null) {
            return false;
        }
        if (qos < 0 || qos > 2) {
            log.warn("Rejecting outbound delivery to {} on topic {} due to invalid QoS {}",
                    session.getClientId(), topic, qos);
            return false;
        }
        session.ensureInitialized();
        Buffer safePayload = payload != null ? payload : Buffer.buffer();

        // QoS 0: fire-and-forget, does not consume inflight window, dropped when write queue is saturated
        if (qos == 0) {
            MqttEndpoint endpoint = session.getEndpoint();
            if (endpoint == null || !endpoint.isConnected()) {
                return false;
            }
            if (isBackpressured(session)) {
                handleBackpressureDrop(session, topic, 0);
                return false;
            }
            session.getConsecutiveBackpressureDrops().set(0);
            if (onAccepted != null) {
                onAccepted.run();
            }
            writeToEndpoint(session, endpoint, topic, safePayload, MqttQoS.AT_MOST_ONCE, false, retain, 0);
            log.trace("Delivered QoS 0 to {}: topic={}, retain={}", session.getClientId(), topic, retain);
            return true;
        }

        synchronized (session.getDeliveryLock()) {
            if (session.isConnected()
                    && !isBackpressured(session)
                    && session.getInflightCount() < maxInflightMessages) {
                session.getConsecutiveBackpressureDrops().set(0);
                if (onAccepted != null) {
                    onAccepted.run();
                }
                sendTrackedQoSMessage(session, topic, safePayload.getBytes(), qos, retain);
                return true;
            } else if (session.isConnected() || !session.isCleanSession()) {
                boolean queued = enqueueMessage(session, topic, safePayload.getBytes(), qos, retain);
                if (queued && onAccepted != null) {
                    onAccepted.run();
                }
                return queued;
            } else {
                log.trace("Dropping QoS {} message for disconnected clean session {}: topic={}",
                        qos, session.getClientId(), topic);
                return false;
            }
        }
    }

    /**
     * Suppress queue draining while the broker verticle is draining inflight handshakes for shutdown.
     */
    public void setDraining(boolean draining) {
        this.draining.set(draining);
    }

    public boolean isDraining() {
        return this.draining.get();
    }

    /**
     * Drain queued messages into the inflight window when capacity and write-queue headroom are available.
     */
    public void drainQueue(ClientSession session) {
        if (session == null || draining.get()) {
            return;
        }
        session.ensureInitialized();

        boolean drainedAny = false;
        synchronized (session.getDeliveryLock()) {
            while (session.isConnected()
                    && !isBackpressured(session)
                    && session.getInflightCount() < maxInflightMessages
                    && !session.getPendingQueue().isEmpty()) {
                ClientSession.QueuedMessage queued = session.getPendingQueue().poll();
                if (queued == null) {
                    break;
                }
                sendTrackedQoSMessage(session, queued.getTopic(), queued.getPayload(),
                        queued.getQos(), queued.isRetain());
                drainedAny = true;
            }

            if (drainedAny && !session.isCleanSession()) {
                persistQueueAsync(session);
            }
        }
    }

    /**
     * Replay all unacknowledged outbound QoS 1/2 packets in order on reconnect,
     * then drain any queued messages into remaining inflight capacity.
     */
    public void replaySession(ClientSession session) {
        if (session == null) {
            return;
        }
        session.ensureInitialized();

        synchronized (session.getDeliveryLock()) {
            if (!session.isConnected()) {
                return;
            }

            MqttEndpoint endpoint = session.getEndpoint();
            List<ClientSession.PendingMessage> pendingMessages = new ArrayList<>();
            pendingMessages.addAll(session.getPendingQoS1().values());
            pendingMessages.addAll(session.getPendingQoS2().values());

            pendingMessages.sort(Comparator
                    .comparingLong(ClientSession.PendingMessage::getSequence)
                    .thenComparing(m -> m.getSentAt() != null ? m.getSentAt() : Instant.EPOCH)
                    .thenComparingInt(ClientSession.PendingMessage::getMessageId));

            for (ClientSession.PendingMessage pending : pendingMessages) {
                if (!session.isConnected() || isBackpressured(session)) {
                    return;
                }

                pending.setSentAt(Instant.now());

                if (pending.getState() == ClientSession.DeliveryState.PUBREC_RECEIVED) {
                    endpoint.publishRelease(pending.getMessageId());
                    log.debug("Replayed PUBREL on reconnect to {}: messageId={}",
                            session.getClientId(), pending.getMessageId());
                } else {
                    byte[] bytes = pending.getPayload() != null ? pending.getPayload() : new byte[0];
                    writeToEndpoint(
                            session,
                            endpoint,
                            pending.getTopic(),
                            Buffer.buffer(bytes),
                            MqttQoS.valueOf(pending.getQos()),
                            true, // DUP=1 on reconnect replay (MQTT 3.1.1 Section 4.4)
                            pending.isRetain(),
                            pending.getMessageId());
                    log.debug("Replayed QoS {} PUBLISH (DUP=1) on reconnect to {}: messageId={}, topic={}",
                            pending.getQos(), session.getClientId(), pending.getMessageId(), pending.getTopic());
                }

                if (!session.isCleanSession()) {
                    persistPendingAsync(session, pending);
                }
            }

            // Drain any queued messages if inflight window has capacity
            drainQueue(session);
        }
    }

    private void sendTrackedQoSMessage(ClientSession session, String topic, byte[] payload, int qos, boolean retain) {
        if (qos != 1 && qos != 2) {
            log.warn("Refusing to send tracked QoS message to {} on topic {} with invalid QoS {}",
                    session.getClientId(), topic, qos);
            return;
        }
        int messageId = session.nextMessageId();
        ClientSession.DeliveryState initialState = qos == 1
                ? ClientSession.DeliveryState.WAIT_PUBACK
                : ClientSession.DeliveryState.WAIT_PUBREC;

        ClientSession.PendingMessage pending = ClientSession.PendingMessage.builder()
                .messageId(messageId)
                .topic(topic)
                .payload(payload != null ? payload : new byte[0])
                .qos(qos)
                .retain(retain)
                .state(initialState)
                .sentAt(Instant.now())
                .retryCount(0)
                .sequence(session.nextSequence())
                .build();

        // Register pending state BEFORE sending packet
        if (qos == 1) {
            session.getPendingQoS1().put(messageId, pending);
        } else {
            session.getPendingQoS2().put(messageId, pending);
        }

        if (!session.isCleanSession()) {
            persistPendingAsync(session, pending);
        }

        MqttEndpoint endpoint = session.getEndpoint();
        if (endpoint != null && endpoint.isConnected()) {
            writeToEndpoint(
                    session,
                    endpoint,
                    topic,
                    Buffer.buffer(pending.getPayload()),
                    MqttQoS.valueOf(qos),
                    false, // initial transmission: DUP=0
                    retain,
                    messageId);
            log.trace("Sent QoS {} to {}: messageId={}, topic={}, retain={}, state={}",
                    qos, session.getClientId(), messageId, topic, retain, initialState);
        }
    }

    private void writeToEndpoint(ClientSession session, MqttEndpoint endpoint, String topic, Buffer payload,
            MqttQoS qos, boolean dup, boolean retain, int messageId) {
        session.getPendingOutboundWrites().incrementAndGet();
        try {
            Future<Integer> writeFuture = endpoint.publish(topic, payload, qos, dup, retain, messageId);
            if (writeFuture == null) {
                onWriteCompleted(session);
            } else {
                writeFuture.onComplete(ar -> onWriteCompleted(session));
            }
        } catch (RuntimeException e) {
            onWriteCompleted(session);
            throw e;
        }
    }

    private void onWriteCompleted(ClientSession session) {
        int remaining = session.getPendingOutboundWrites().updateAndGet(v -> Math.max(0, v - 1));
        if (remaining < writeQueueLowWaterMark) {
            session.getConsecutiveBackpressureDrops().set(0);
            if (!session.getPendingQueue().isEmpty() && session.isConnected()) {
                drainQueue(session);
            }
        }
    }

    private void handleBackpressureDrop(ClientSession session, String topic, int qos) {
        MetricsVerticle.incrementMessagesDropped();
        int drops = session.getConsecutiveBackpressureDrops().incrementAndGet();
        log.warn("Outbound write queue saturated for client {} (pendingWrites={}, highWaterMark={}, drops={}); dropping QoS {} message on topic {}",
                session.getClientId(), session.getPendingOutboundWrites().get(), writeQueueHighWaterMark,
                drops, qos, topic);

        if (backpressureDisconnectThreshold > 0 && drops >= backpressureDisconnectThreshold) {
            MqttEndpoint endpoint = session.getEndpoint();
            if (endpoint != null && endpoint.isConnected()) {
                MetricsVerticle.incrementBackpressureDisconnects();
                log.warn("Disconnecting chronically stalled client {} after {} consecutive backpressure drops",
                        session.getClientId(), drops);
                try {
                    endpoint.close();
                } catch (Exception e) {
                    log.debug("Error closing stalled endpoint for {}: {}", session.getClientId(), e.getMessage());
                }
            }
        }
    }

    private boolean enqueueMessage(ClientSession session, String topic, byte[] payload, int qos, boolean retain) {
        if (session.getPendingQueue().size() >= maxQueuedMessages) {
            log.warn("Outbound queue full ({}/{}) for client {}, dropping QoS {} message for topic {}",
                    session.getPendingQueue().size(), maxQueuedMessages, session.getClientId(), qos, topic);
            handleBackpressureDrop(session, topic, qos);
            return false;
        }

        ClientSession.QueuedMessage queued = ClientSession.QueuedMessage.builder()
                .topic(topic)
                .payload(payload != null ? payload : new byte[0])
                .qos(qos)
                .retain(retain)
                .sequence(session.nextSequence())
                .build();

        session.getPendingQueue().add(queued);
        log.debug("Queued QoS {} message for {} (inflight={}/{}, queued={}/{}, pendingWrites={}/{}): topic={}",
                qos, session.getClientId(), session.getInflightCount(), maxInflightMessages,
                session.getPendingQueue().size(), maxQueuedMessages,
                session.getPendingOutboundWrites().get(), writeQueueHighWaterMark, topic);

        if (!session.isCleanSession()) {
            persistQueueAsync(session);
        }
        return true;
    }

    private void persistPendingAsync(ClientSession session, ClientSession.PendingMessage pending) {
        if (sessionManager == null) {
            return;
        }
        sessionManager.savePendingMessage(session.getClientId(), pending)
                .onFailure(err -> log.warn("Failed to persist pending message {} for {}: {}",
                        pending.getMessageId(), session.getClientId(), err.getMessage()));
    }

    private void persistQueueAsync(ClientSession session) {
        if (sessionManager == null) {
            return;
        }
        List<ClientSession.QueuedMessage> snapshot = new ArrayList<>(session.getPendingQueue());
        sessionManager.saveQueuedMessages(session.getClientId(), snapshot)
                .onFailure(err -> log.warn("Failed to persist queued messages for {}: {}",
                        session.getClientId(), err.getMessage()));
    }
}
