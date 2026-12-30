package org.dynabot.retain;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.vertx.core.buffer.Buffer;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Represents a retained MQTT message.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class RetainedMessage {

    /**
     * The topic this message is retained for
     */
    private String topic;

    /**
     * The message payload
     */
    private byte[] payload;

    /**
     * The QoS level of the message
     */
    private int qos;

    /**
     * Timestamp when the message was stored
     */
    private long timestamp;

    /**
     * Get payload as Vert.x Buffer
     */
    @JsonIgnore
    public Buffer getPayloadAsBuffer() {
        return payload != null ? Buffer.buffer(payload) : Buffer.buffer();
    }

    /**
     * Check if this is an empty message (used to clear retain)
     */
    @JsonIgnore
    public boolean isEmpty() {
        return payload == null || payload.length == 0;
    }
}
