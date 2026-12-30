package org.dynabot.acl;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * ACL (Access Control List) Rule.
 * Defines permission rules for MQTT operations.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AclRule {

    /**
     * Rule ID for identification
     */
    private String id;

    /**
     * Client ID pattern (supports wildcards: * for any, prefix* for starts-with)
     */
    private String clientIdPattern;

    /**
     * Username pattern (supports wildcards)
     */
    private String usernamePattern;

    /**
     * Action: connect, publish, subscribe
     */
    private String action;

    /**
     * Topic pattern with MQTT wildcards (+, #)
     */
    private String topicPattern;

    /**
     * Whether this rule allows or denies the action
     */
    private boolean allow;

    /**
     * Priority (higher = evaluated first). Default is 0.
     */
    @Builder.Default
    private int priority = 0;

    /**
     * Check if this rule matches the given criteria
     */
    public boolean matches(String clientId, String username, String actionToCheck, String topic) {
        // Check action
        if (!action.equals("*") && !action.equalsIgnoreCase(actionToCheck)) {
            return false;
        }

        // Check client ID pattern
        if (!matchesPattern(clientIdPattern, clientId)) {
            return false;
        }

        // Check username pattern
        if (!matchesPattern(usernamePattern, username)) {
            return false;
        }

        // Check topic pattern (only for publish/subscribe actions)
        if (topic != null && topicPattern != null && !topicPattern.isEmpty()) {
            // Validate required placeholders are present before matching
            if (topicPattern.contains("${clientId}") && (clientId == null || clientId.isEmpty())) {
                return false;
            }
            if (topicPattern.contains("${username}") && (username == null || username.isEmpty())) {
                return false;
            }

            boolean topicIsWildcardFilter = topic.indexOf('+') >= 0 || topic.indexOf('#') >= 0;
            if (!allow && topicIsWildcardFilter
                    && (AclProvider.ACTION_SUBSCRIBE.equalsIgnoreCase(actionToCheck) || "*".equals(actionToCheck))) {
                // Deny rules match if the requested wildcard subscription filter overlaps the deny pattern
                if (!topicsOverlapWithInterpolation(topicPattern, clientId, username, topic)) {
                    return false;
                }
            } else {
                if (!matchesTopicWithInterpolation(topicPattern, clientId, username, topic)) {
                    return false;
                }
            }
        }

        return true;
    }

    /**
     * Simple pattern matching with wildcard support
     */
    private boolean matchesPattern(String pattern, String value) {
        if (pattern == null || pattern.isEmpty() || pattern.equals("*")) {
            return true;
        }
        if (value == null) {
            return false;
        }

        // Handle prefix wildcard (e.g., "device-*")
        if (pattern.endsWith("*")) {
            String prefix = pattern.substring(0, pattern.length() - 1);
            return value.startsWith(prefix);
        }

        // Handle suffix wildcard (e.g., "*-sensor")
        if (pattern.startsWith("*")) {
            String suffix = pattern.substring(1);
            return value.endsWith(suffix);
        }

        return pattern.equals(value);
    }

    /**
     * Interpolate ${clientId} and ${username} placeholders in a topic pattern segment.
     * Segments containing placeholders are always matched literally (never treated as MQTT wildcards).
     */
    private static String interpolateSegment(String segment, String clientId, String username) {
        String result = segment;
        if (result.contains("${clientId}")) {
            result = result.replace("${clientId}", clientId);
        }
        if (result.contains("${username}")) {
            result = result.replace("${username}", username);
        }
        return result;
    }

    private static boolean hasPlaceholder(String segment) {
        return segment.contains("${clientId}") || segment.contains("${username}");
    }

    /**
     * Check whether rulePattern (with optional ${clientId}/${username} placeholders) covers the given topic or filter.
     * For concrete topics, this is standard MQTT topic matching (including parent-level '#' matching).
     * For wildcard subscription filters, an allow rule only matches if it covers the entire filter.
     */
    private static boolean matchesTopicWithInterpolation(String rawPattern, String clientId, String username,
            String topic) {
        String[] rawPatternParts = rawPattern.split("/", -1);
        String[] topicParts = topic.split("/", -1);

        int patternIdx = 0;
        int topicIdx = 0;

        while (patternIdx < rawPatternParts.length && topicIdx < topicParts.length) {
            String rawPart = rawPatternParts[patternIdx];
            boolean interpolated = hasPlaceholder(rawPart);
            String patternPart = interpolated ? interpolateSegment(rawPart, clientId, username) : rawPart;
            String topicPart = topicParts[topicIdx];

            if (!interpolated && patternPart.equals("#")) {
                return true;
            } else if (!interpolated && patternPart.equals("+")) {
                // '+' covers a single level (literal or '+'), but does NOT cover multi-level '#'
                if (topicPart.equals("#")) {
                    return false;
                }
                patternIdx++;
                topicIdx++;
            } else if (patternPart.equals(topicPart)) {
                patternIdx++;
                topicIdx++;
            } else {
                return false;
            }
        }

        // Handle MQTT parent-level '#' (e.g., "a/b/#" matches "a/b")
        if (topicIdx == topicParts.length
                && patternIdx == rawPatternParts.length - 1
                && !hasPlaceholder(rawPatternParts[patternIdx])
                && rawPatternParts[patternIdx].equals("#")) {
            return true;
        }

        return patternIdx == rawPatternParts.length && topicIdx == topicParts.length;
    }

    /**
     * Check whether a rule pattern (with optional ${clientId}/${username} placeholders) overlaps
     * with a subscription filter (i.e., there exists at least one concrete topic matched by both).
     */
    private static boolean topicsOverlapWithInterpolation(String rawPattern, String clientId, String username,
            String filter) {
        String[] rawPatternParts = rawPattern.split("/", -1);
        String[] filterParts = filter.split("/", -1);

        int pIdx = 0;
        int fIdx = 0;

        while (pIdx < rawPatternParts.length && fIdx < filterParts.length) {
            String rawPart = rawPatternParts[pIdx];
            boolean interpolated = hasPlaceholder(rawPart);
            String pPart = interpolated ? interpolateSegment(rawPart, clientId, username) : rawPart;
            String fPart = filterParts[fIdx];

            if ((!interpolated && pPart.equals("#")) || fPart.equals("#")) {
                return true;
            }
            if ((!interpolated && pPart.equals("+")) || fPart.equals("+") || pPart.equals(fPart)) {
                pIdx++;
                fIdx++;
            } else {
                return false;
            }
        }

        if (pIdx == rawPatternParts.length && fIdx == filterParts.length) {
            return true;
        }
        if (fIdx == filterParts.length
                && pIdx == rawPatternParts.length - 1
                && !hasPlaceholder(rawPatternParts[pIdx])
                && rawPatternParts[pIdx].equals("#")) {
            return true;
        }
        if (pIdx == rawPatternParts.length
                && fIdx == filterParts.length - 1
                && filterParts[fIdx].equals("#")) {
            return true;
        }
        return false;
    }

    /**
     * Check whether two MQTT topic patterns/filters overlap (share at least one concrete topic).
     */
    public static boolean topicsOverlap(String patternA, String patternB) {
        if (patternA == null || patternB == null) {
            return false;
        }
        return topicsOverlapWithInterpolation(patternA, null, null, patternB);
    }
}
