package org.dynabot.subscription;

import java.util.Objects;
import java.util.Optional;

/**
 * Parses and validates MQTT 5.0 Shared Subscription topic filters ({@code $share/{ShareName}/{filter}}).
 */
public final class SharedSubscription {

    public static final String SHARED_PREFIX = "$share/";

    private final String group;
    private final String topicFilter;
    private final String rawFilter;

    private SharedSubscription(String group, String topicFilter, String rawFilter) {
        this.group = group;
        this.topicFilter = topicFilter;
        this.rawFilter = rawFilter;
    }

    public String getGroup() {
        return group;
    }

    public String getTopicFilter() {
        return topicFilter;
    }

    public String getRawFilter() {
        return rawFilter;
    }

    /**
     * Check whether a topic filter uses the {@code $share/} prefix.
     */
    public static boolean isSharedFilter(String topicFilter) {
        return topicFilter != null && topicFilter.startsWith(SHARED_PREFIX);
    }

    /**
     * Parse and validate a {@code $share/{group}/{filter}} topic filter.
     * Per MQTT 5.0 Section 4.8.2:
     * <ul>
     *   <li>{@code group} (ShareName) must be at least 1 character and must not contain {@code /}, {@code +}, {@code #}, or {@code \u0000}.</li>
     *   <li>{@code filter} must be a non-empty valid MQTT topic filter.</li>
     * </ul>
     *
     * @return Optional containing the parsed SharedSubscription, or empty if not a valid shared subscription.
     */
    public static Optional<SharedSubscription> parse(String rawFilter) {
        if (!isSharedFilter(rawFilter)) {
            return Optional.empty();
        }
        int afterPrefix = SHARED_PREFIX.length();
        int slashIdx = rawFilter.indexOf('/', afterPrefix);
        if (slashIdx <= afterPrefix || slashIdx >= rawFilter.length() - 1) {
            return Optional.empty();
        }

        String group = rawFilter.substring(afterPrefix, slashIdx);
        String filter = rawFilter.substring(slashIdx + 1);

        if (!isValidShareName(group) || !isValidStandardTopicFilter(filter)) {
            return Optional.empty();
        }

        return Optional.of(new SharedSubscription(group, filter, rawFilter));
    }

    /**
     * Validate a ShareName (group identifier).
     */
    public static boolean isValidShareName(String group) {
        if (group == null || group.isEmpty()) {
            return false;
        }
        for (int i = 0; i < group.length(); i++) {
            char c = group.charAt(i);
            if (c == '/' || c == '+' || c == '#' || c == '\u0000') {
                return false;
            }
        }
        return true;
    }

    /**
     * Validate a standard (non-shared) MQTT topic filter per MQTT 3.1.1 Section 4.7.
     */
    public static boolean isValidStandardTopicFilter(String topicFilter) {
        if (topicFilter == null || topicFilter.isEmpty() || topicFilter.indexOf('\u0000') >= 0) {
            return false;
        }

        String[] levels = topicFilter.split("/", -1);
        for (int i = 0; i < levels.length; i++) {
            String level = levels[i];
            if (level.contains("#")) {
                if (!level.equals("#") || i != levels.length - 1) {
                    return false;
                }
            }
            if (level.contains("+") && !level.equals("+")) {
                return false;
            }
        }
        return true;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof SharedSubscription that)) {
            return false;
        }
        return Objects.equals(group, that.group)
                && Objects.equals(topicFilter, that.topicFilter)
                && Objects.equals(rawFilter, that.rawFilter);
    }

    @Override
    public int hashCode() {
        return Objects.hash(group, topicFilter, rawFilter);
    }

    @Override
    public String toString() {
        return rawFilter;
    }
}
