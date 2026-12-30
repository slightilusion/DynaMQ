package org.dynabot.session;

import io.vertx.core.Future;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory bounded FIFO offline message store used when Redis is disabled.
 */
@Slf4j
public class LocalOfflineMessageStore implements OfflineMessageStore {

    private final int maxQueueSize;
    private final ConcurrentHashMap<String, Deque<OfflineMessage>> queues = new ConcurrentHashMap<>();

    public LocalOfflineMessageStore(int maxQueueSize) {
        this.maxQueueSize = maxQueueSize;
    }

    @Override
    public Future<Void> enqueue(String clientId, OfflineMessage message) {
        if (clientId == null || message == null || maxQueueSize <= 0) {
            return Future.succeededFuture();
        }

        Deque<OfflineMessage> queue = queues.computeIfAbsent(clientId, k -> new ArrayDeque<>());
        synchronized (queue) {
            queue.addLast(message);
            while (queue.size() > maxQueueSize) {
                queue.pollFirst();
            }
        }
        log.debug("Enqueued local offline message for {} (topic={}, qos={})",
                clientId, message.getTopic(), message.getQos());
        return Future.succeededFuture();
    }

    @Override
    public Future<List<OfflineMessage>> drain(String clientId) {
        if (clientId == null) {
            return Future.succeededFuture(Collections.emptyList());
        }

        Deque<OfflineMessage> queue = queues.remove(clientId);
        if (queue == null) {
            return Future.succeededFuture(Collections.emptyList());
        }

        List<OfflineMessage> drained;
        synchronized (queue) {
            drained = new ArrayList<>(queue);
            queue.clear();
        }
        return Future.succeededFuture(drained);
    }

    @Override
    public Future<Void> clear(String clientId) {
        if (clientId != null) {
            queues.remove(clientId);
        }
        return Future.succeededFuture();
    }
}
