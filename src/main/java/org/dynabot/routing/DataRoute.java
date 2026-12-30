package org.dynabot.routing;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Data route configuration for MQTT to Kafka forwarding.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DataRoute {

    private String id;
    private String mqttTopicPattern; // MQTT topic pattern (supports + and #)
    private String kafkaTopic; // Target Kafka topic
    private boolean enabled;
    private TransformType transformType;
    private String description;

    // Compiled regex pattern (transient, not serialized)
    private volatile transient Pattern compiledPattern;

    public enum TransformType {
        RAW, // Forward raw payload
        JSON_WRAP // Wrap in JSON envelope with metadata
    }

    /**
     * Generate a new unique ID for this route
     */
    public static String generateId() {
        return "route-" + UUID.randomUUID().toString().substring(0, 8);
    }

    /**
     * Compile the MQTT topic pattern to a regex pattern safely.
     * Splits on '/' and quotes every literal segment with Pattern.quote()
     * before translating standalone MQTT '+' and trailing '#' wildcards,
     * preventing PatternSyntaxException and ReDoS from regex metacharacters.
     */
    public Pattern getCompiledPattern() {
        Pattern local = compiledPattern;
        if (local == null && mqttTopicPattern != null) {
            String[] segments = mqttTopicPattern.split("/", -1);
            StringBuilder regex = new StringBuilder("^");

            for (int i = 0; i < segments.length; i++) {
                String segment = segments[i];
                boolean isLast = (i == segments.length - 1);

                if (isLast && "#".equals(segment)) {
                    if (i == 0) {
                        regex.append(".*");
                    } else if (i == 1 && segments[0].isEmpty()) {
                        // Leading slash pattern "/#" matches "/" and anything under "/"
                        regex.append("/.*");
                    } else {
                        // MQTT multi-level wildcard matches parent level and any sub-levels
                        regex.append("(?:/.*)?");
                    }
                } else {
                    if (i > 0) {
                        regex.append('/');
                    }
                    if ("+".equals(segment)) {
                        regex.append("[^/]*");
                    } else {
                        regex.append(Pattern.quote(segment));
                    }
                }
            }

            regex.append('$');
            local = Pattern.compile(regex.toString());
            compiledPattern = local;
        }
        return local;
    }

    /**
     * Check if this route matches the given MQTT topic
     */
    public boolean matches(String mqttTopic) {
        if (!enabled || mqttTopic == null) {
            return false;
        }
        Pattern pattern = getCompiledPattern();
        return pattern != null && pattern.matcher(mqttTopic).matches();
    }

    /**
     * Reset compiled pattern (call after changing mqttTopicPattern)
     */
    public void resetPattern() {
        this.compiledPattern = null;
    }
}
