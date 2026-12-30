package org.dynabot.mqtt.delivery;

import io.netty.handler.codec.mqtt.MqttQoS;
import io.vertx.core.buffer.Buffer;
import io.vertx.mqtt.MqttEndpoint;
import lombok.extern.slf4j.Slf4j;
import org.dynabot.config.AppConfig;
import org.dynabot.session.ClientSession;
import org.dynabot.session.SessionManager;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Shared outbound MQTT delivery helper.
 * Registers QoS 1/2 pending state before sending, enforces per-session inflight windows
 * and bounded queues, persists persistent-session inflight state asynchronously, and
 * replays inflight packets in order on reconnect.
 */
@Slf4j
public class OutboundMessageDelivery {

    private final SessionManager sessionManager;
    private final int maxInflightMessages;
    private final int maxQueuedMessages;

    public OutboundMessageDelivery(SessionManager sessionManager, AppConfig config) {
        this(sessionManager, config.getMaxInflightMessages(), config.getMaxQueuedMessages());
    }

    public OutboundMessageDelivery(SessionManager sessionManager, int maxInflightMessages, int maxQueuedMessages) {
        this.sessionManager = sessionManager;
        this.maxInflightMessages = Math.max(1, maxInflightMessages);
        this.maxQueuedMessages = Math.max(1, maxQueuedMessages);
    }

    /**
     * Deliver a message to a target client session.
     *
     * @param session Target client session
     * @param topic   MQTT topic
     * @param payload Message payload
     * @param qos     Effective QoS (0, 1, or 2)
     * @param retain  Retain flag (must be false for live deliveries, true for retained deliveries on subscribe)
     */
    public void deliver(ClientSession session, String topic, Buffer payload, int qos, boolean retain) {
        if (session == null || topic == null) {
            return;
        }
        session.ensureInitialized();
        Buffer safePayload = payload != null ? payload : Buffer.buffer();

        // QoS 0: fire-and-forget, does not consume inflight window
        if (qos <= 0) {
            MqttEndpoint endpoint = session.getEndpoint();
            if (endpoint != null && endpoint.isConnected()) {
                endpoint.publish(topic, safePayload, MqttQoS.AT_MOST_ONCE, false, retain, 0);
                log.trace("Delivered QoS 0 to {}: topic={}, retain={}", session.getClientId(), topic, retain);
            }
            return;
        }

        synchronized (session.getDeliveryLock()) {
            if (session.isConnected() && session.getInflightCount() < maxInflightMessages) {
                sendTrackedQoSMessage(session, topic, safePayload.getBytes(), qos, retain);
            } else if (session.isConnected() || !session.isCleanSession()) {
                enqueueMessage(session, topic, safePayload.getBytes(), qos, retain);
            } else {
                log.trace("Dropping QoS {} message for disconnected clean session {}: topic={}",
                        qos, session.getClientId(), topic);
            }
        }
    }

    /**
     * Drain queued messages into the inflight window when capacity becomes available.
     */
    public void drainQueue(ClientSession session) {
        if (session == null) {
            return;
        }
        session.ensureInitialized();

        boolean drainedAny = false;
        synchronized (session.getDeliveryLock()) {
            while (session.isConnected()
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
                if (!session.isConnected()) {
                    return;
                }

                pending.setSentAt(Instant.now());

                if (pending.getState() == ClientSession.DeliveryState.PUBREC_RECEIVED) {
                    endpoint.publishRelease(pending.getMessageId());
                    log.debug("Replayed PUBREL on reconnect to {}: messageId={}",
                            session.getClientId(), pending.getMessageId());
                } else {
                    byte[] bytes = pending.getPayload() != null ? pending.getPayload() : new byte[0];
                    endpoint.publish(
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
            endpoint.publish(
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

    private void enqueueMessage(ClientSession session, String topic, byte[] payload, int qos, boolean retain) {
        if (session.getPendingQueue().size() >= maxQueuedMessages) {
            log.warn("Outbound queue full ({}/{}) for client {}, dropping QoS {} message for topic {}",
                    session.getPendingQueue().size(), maxQueuedMessages, session.getClientId(), qos, topic);
            return;
        }

        ClientSession.QueuedMessage queued = ClientSession.QueuedMessage.builder()
                .topic(topic)
                .payload(payload != null ? payload : new byte[0])
                .qos(qos)
                .retain(retain)
                .sequence(session.nextSequence())
                .build();

        session.getPendingQueue().add(queued);
        log.debug("Queued QoS {} message for {} (inflight={}/{}, queued={}/{}): topic={}",
                qos, session.getClientId(), session.getInflightCount(), maxInflightMessages,
                session.getPendingQueue().size(), maxQueuedMessages, topic);

        if (!session.isCleanSession()) {
            persistQueueAsync(session);
        }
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
