package org.dynabot.session;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.vertx.mqtt.MqttEndpoint;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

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

    // Whether this session was restored from persistent storage
    @JsonIgnore
    private transient boolean restored;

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

    // Session state for QoS > 0
    @Builder.Default
    private ConcurrentHashMap<Integer, PendingMessage> pendingQoS1 = new ConcurrentHashMap<>();
    @Builder.Default
    private ConcurrentHashMap<Integer, PendingMessage> pendingQoS2 = new ConcurrentHashMap<>();

    // Message ID counter (using AtomicInteger for lock-free concurrency)
    @Builder.Default
    private AtomicInteger messageIdCounter = new AtomicInteger(0);

    /**
     * Get next message ID (1-65535) using lock-free atomic operation.
     */
    public int nextMessageId() {
        return messageIdCounter.updateAndGet(current -> (current % 65535) + 1);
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
        subscriptions.put(topicFilter, qos);
    }

    /**
     * Remove a subscription
     */
    public void removeSubscription(String topicFilter) {
        subscriptions.remove(topicFilter);
    }

    /**
     * Get all subscription topic filters
     */
    @JsonIgnore
    public Set<String> getSubscriptionTopics() {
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
     * Pending message for QoS 1/2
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
        private Instant sentAt;
        private int retryCount;
    }
}
