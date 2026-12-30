package org.dynabot.session;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.vertx.core.Context;
import io.vertx.mqtt.MqttEndpoint;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Represents an MQTT client session.
 * Stores client state, subscriptions, and pending messages.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class ClientSession {

    private String clientId;
    private String username;
    private boolean cleanSession;
    private int keepAliveSeconds;
    private Instant connectedAt;
    private Instant lastActivityAt;

    // Unique epoch token for this connection instance
    private String connectionId;

    // The MQTT endpoint for this session
    @JsonIgnore
    private transient MqttEndpoint endpoint;

    // The Vert.x event loop context owning this session's TCP connection
    @JsonIgnore
    private transient Context context;

    // Whether this session was restored from persistent storage on reconnect
    @JsonIgnore
    private transient boolean restored;

    // Per-session lock for atomic inflight window and queue operations
    @JsonIgnore
    @Builder.Default
    private transient Object deliveryLock = new Object();

    // Timestamp (epoch ms) of the last connection TTL refresh in Redis
    @JsonIgnore
    private transient volatile long lastConnectionRefreshMillis;

    // The node/verticle this session is connected to
    private String nodeId;
    private String verticleId;

    // Subscriptions: topic filter -> QoS level
    @Builder.Default
    private ConcurrentHashMap<String, Integer> subscriptions = new ConcurrentHashMap<>();

    // Will message (if configured)
    private WillMessage willMessage;

    // Outbound session state for QoS > 0 (persisted via dedicated Redis hashes)
    @JsonIgnore
    @Builder.Default
    private ConcurrentHashMap<Integer, PendingMessage> pendingQoS1 = new ConcurrentHashMap<>();
    @JsonIgnore
    @Builder.Default
    private ConcurrentHashMap<Integer, PendingMessage> pendingQoS2 = new ConcurrentHashMap<>();

    // Inbound QoS 2 packet IDs awaiting PUBREL (separate from outbound maps)
    @JsonIgnore
    @Builder.Default
    private Set<Integer> inboundQoS2 = ConcurrentHashMap.newKeySet();

    // Bounded queue for excess outbound QoS 1/2 messages when inflight window is full or offline
    @JsonIgnore
    @Builder.Default
    private ConcurrentLinkedQueue<QueuedMessage> pendingQueue = new ConcurrentLinkedQueue<>();

    // Message ID counter (using AtomicInteger for lock-free concurrency)
    @Builder.Default
    private AtomicInteger messageIdCounter = new AtomicInteger(0);

    // Monotonic sequence counter for deterministic ordered replay
    @Builder.Default
    private AtomicLong sequenceCounter = new AtomicLong(0);

    // Per-endpoint in-flight Netty socket writes for write-queue backpressure tracking
    @JsonIgnore
    @Builder.Default
    private transient AtomicInteger pendingOutboundWrites = new AtomicInteger(0);

    // Consecutive backpressure drops for stalled-client detection
    @JsonIgnore
    @Builder.Default
    private transient AtomicInteger consecutiveBackpressureDrops = new AtomicInteger(0);

    /**
     * Ensure all transient/ignored collections and locks are initialized after deserialization.
     */
    public void ensureInitialized() {
        if (deliveryLock == null) {
            deliveryLock = new Object();
        }
        if (subscriptions == null) {
            subscriptions = new ConcurrentHashMap<>();
        }
        if (pendingQoS1 == null) {
            pendingQoS1 = new ConcurrentHashMap<>();
        }
        if (pendingQoS2 == null) {
            pendingQoS2 = new ConcurrentHashMap<>();
        }
        if (inboundQoS2 == null) {
            inboundQoS2 = ConcurrentHashMap.newKeySet();
        }
        if (pendingQueue == null) {
            pendingQueue = new ConcurrentLinkedQueue<>();
        }
        if (messageIdCounter == null) {
            messageIdCounter = new AtomicInteger(0);
        }
        if (sequenceCounter == null) {
            sequenceCounter = new AtomicLong(0);
        }
        if (pendingOutboundWrites == null) {
            pendingOutboundWrites = new AtomicInteger(0);
        }
        if (consecutiveBackpressureDrops == null) {
            consecutiveBackpressureDrops = new AtomicInteger(0);
        }
    }

    /**
     * Get next unique message ID (1-65535) that is not currently in pendingQoS1 or pendingQoS2.
     */
    public int nextMessageId() {
        ensureInitialized();
        for (int attempt = 0; attempt < 65535; attempt++) {
            int candidate = messageIdCounter.updateAndGet(current -> (current % 65535) + 1);
            if (!pendingQoS1.containsKey(candidate) && !pendingQoS2.containsKey(candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException("No available MQTT packet identifiers for client " + clientId);
    }

    /**
     * Get next monotonic sequence number for ordered message tracking.
     */
    public long nextSequence() {
        ensureInitialized();
        return sequenceCounter.incrementAndGet();
    }

    /**
     * Get current outbound inflight count (QoS 1 + QoS 2).
     */
    @JsonIgnore
    public int getInflightCount() {
        ensureInitialized();
        return pendingQoS1.size() + pendingQoS2.size();
    }

    /**
     * Track an inbound QoS 2 packet ID.
     *
     * @return true if this packet ID is new, false if it is a duplicate awaiting PUBREL
     */
    public boolean addInboundQoS2(int messageId) {
        ensureInitialized();
        return inboundQoS2.add(messageId);
    }

    /**
     * Remove an inbound QoS 2 packet ID after PUBREL is handled.
     *
     * @return true if the packet ID was tracked
     */
    public boolean removeInboundQoS2(int messageId) {
        ensureInitialized();
        return inboundQoS2.remove(messageId);
    }

    /**
     * Check whether this session holds any persistent state (subscriptions, inflight, inbound QoS 2, or queue).
     */
    @JsonIgnore
    public boolean hasPersistentState() {
        ensureInitialized();
        return !subscriptions.isEmpty()
                || !pendingQoS1.isEmpty()
                || !pendingQoS2.isEmpty()
                || !inboundQoS2.isEmpty()
                || !pendingQueue.isEmpty();
    }

    /**
     * Update last activity timestamp
     */
    public void touch() {
        this.lastActivityAt = Instant.now();
    }

    /**
     * Add a subscription
     */
    public void addSubscription(String topicFilter, int qos) {
        ensureInitialized();
        subscriptions.put(topicFilter, qos);
    }

    /**
     * Remove a subscription
     *
     * @return true if the subscription existed and was removed
     */
    public boolean removeSubscription(String topicFilter) {
        ensureInitialized();
        return subscriptions.remove(topicFilter) != null;
    }

    /**
     * Get all subscription topic filters
     */
    @JsonIgnore
    public Set<String> getSubscriptionTopics() {
        ensureInitialized();
        return subscriptions.keySet();
    }

    /**
     * Check if connected
     */
    @JsonIgnore
    public boolean isConnected() {
        return endpoint != null && endpoint.isConnected();
    }

    /**
     * Execute an action on the Vert.x event loop context that owns this session's TCP connection.
     */
    public void runOnContext(Runnable action) {
        Context ownerContext = this.context;
        if (ownerContext != null) {
            ownerContext.runOnContext(v -> action.run());
        } else {
            action.run();
        }
    }

    /**
     * Explicit QoS 1/2 outbound delivery state.
     */
    public enum DeliveryState {
        WAIT_PUBACK,
        WAIT_PUBREC,
        PUBREC_RECEIVED
    }

    /**
     * Will message structure
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class WillMessage {
        private String topic;
        private byte[] payload;
        private int qos;
        private boolean retain;
    }

    /**
     * Pending outbound message for QoS 1/2
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class PendingMessage {
        private int messageId;
        private String topic;
        private byte[] payload;
        private int qos;
        private boolean retain;
        private DeliveryState state;
        private Instant sentAt;
        private int retryCount;
        private long sequence;
    }

    /**
     * Queued outbound QoS 1/2 message awaiting inflight window capacity or reconnect.
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class QueuedMessage {
        private String topic;
        private byte[] payload;
        private int qos;
        private boolean retain;
        private long sequence;
    }
}
