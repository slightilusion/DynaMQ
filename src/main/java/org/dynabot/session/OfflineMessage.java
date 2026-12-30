package org.dynabot.session;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.vertx.core.buffer.Buffer;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Represents a queued MQTT message for a disconnected persistent client.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class OfflineMessage {

    private String topic;
    private byte[] payload;
    private int qos;
    private boolean retain;
    private long timestamp;

    @JsonIgnore
    public Buffer getPayloadAsBuffer() {
        return payload != null ? Buffer.buffer(payload) : Buffer.buffer();
    }
}
