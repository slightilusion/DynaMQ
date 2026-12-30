package org.dynabot.retain;

import java.util.List;

/**
 * A cursor-paginated slice of retained MQTT messages.
 */
public record RetainedMessagePage(List<RetainedMessage> messages, String nextCursor, boolean hasMore) {

    public RetainedMessagePage {
        messages = messages != null ? List.copyOf(messages) : List.of();
        nextCursor = (nextCursor == null || nextCursor.isBlank()) ? "0" : nextCursor;
    }
}
