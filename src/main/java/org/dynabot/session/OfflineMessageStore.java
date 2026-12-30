package org.dynabot.session;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import org.dynabot.config.AppConfig;

import java.util.List;

/**
 * Store for bounded offline QoS 1/2 message queues for disconnected persistent MQTT clients.
 */
public interface OfflineMessageStore {

    /**
     * Create an offline message store based on configuration.
     */
    static OfflineMessageStore create(Vertx vertx, AppConfig config) {
        if (config.isRedisEnabled()) {
            return new RedisOfflineMessageStore(vertx, config);
        } else {
            return new LocalOfflineMessageStore(config.getOfflineQueueMaxSize());
        }
    }

    /**
     * Enqueue an offline message for a client (FIFO, bounded max size dropping oldest on overflow).
     */
    Future<Void> enqueue(String clientId, OfflineMessage message);

    /**
     * Atomically drain all queued offline messages for a client in FIFO order.
     */
    Future<List<OfflineMessage>> drain(String clientId);

    /**
     * Clear all queued offline messages for a client (e.g., on clean session connect).
     */
    Future<Void> clear(String clientId);
}
