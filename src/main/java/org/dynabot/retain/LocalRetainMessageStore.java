package org.dynabot.retain;

import io.vertx.core.Future;
import io.vertx.core.buffer.Buffer;
import lombok.extern.slf4j.Slf4j;
import org.dynabot.config.AppConfig;

import java.util.List;
import java.util.Optional;
import java.util.function.LongSupplier;

/**
 * Local in-memory implementation of RetainMessageStore backed by a bounded LRU cache.
 * Suitable for single-node deployments or development.
 */
@Slf4j
public class LocalRetainMessageStore implements RetainMessageStore {

    private final BoundedRetainCache store;
    private final LongSupplier clockMillis;

    public LocalRetainMessageStore() {
        this(BoundedRetainCache.DEFAULT_MAX_ENTRIES,
                BoundedRetainCache.DEFAULT_MAX_PAYLOAD_BYTES,
                BoundedRetainCache.DEFAULT_TTL_SECONDS);
    }

    public LocalRetainMessageStore(AppConfig config) {
        this(config.getRetainMaxEntries(), config.getRetainMaxPayloadBytes(), config.getRetainTtlSeconds());
    }

    public LocalRetainMessageStore(int maxEntries, long maxPayloadBytes, long ttlSeconds) {
        this(maxEntries, maxPayloadBytes, ttlSeconds, System::currentTimeMillis);
    }

    LocalRetainMessageStore(int maxEntries, long maxPayloadBytes, long ttlSeconds, LongSupplier clockMillis) {
        this.clockMillis = clockMillis != null ? clockMillis : System::currentTimeMillis;
        this.store = new BoundedRetainCache(maxEntries, maxPayloadBytes, ttlSeconds, this.clockMillis);
    }

    @Override
    public Future<Void> store(String topic, Buffer payload, int qos) {
        if (payload == null || payload.length() == 0) {
            // Empty payload means remove the retained message
            return remove(topic);
        }

        RetainedMessage message = RetainedMessage.builder()
                .topic(topic)
                .payload(payload.getBytes())
                .qos(qos)
                .timestamp(clockMillis.getAsLong())
                .build();

        if (store.put(topic, message)) {
            log.debug("Stored retain message for topic: {}, size: {}", topic, payload.length());
        }
        return Future.succeededFuture();
    }

    @Override
    public Future<Optional<RetainedMessage>> get(String topic) {
        RetainedMessage message = store.get(topic);
        return Future.succeededFuture(Optional.ofNullable(message));
    }

    @Override
    public Future<Void> remove(String topic) {
        RetainedMessage removed = store.remove(topic);
        if (removed != null) {
            log.debug("Removed retain message for topic: {}", topic);
        }
        return Future.succeededFuture();
    }

    @Override
    public Future<List<RetainedMessage>> getMatching(String topicFilter) {
        List<RetainedMessage> result = store.getMatching(topicFilter);
        log.debug("Found {} retain messages matching filter: {}", result.size(), topicFilter);
        return Future.succeededFuture(result);
    }

    /**
     * Get the number of retained messages (for testing/metrics)
     */
    public int getRetainCount() {
        return store.size();
    }

    /**
     * Get current total payload bytes stored in the local retain cache.
     */
    public long getCurrentPayloadBytes() {
        return store.getCurrentPayloadBytes();
    }
}
