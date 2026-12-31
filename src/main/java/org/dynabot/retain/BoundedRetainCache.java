package org.dynabot.retain;

import lombok.extern.slf4j.Slf4j;
import org.dynabot.metrics.MetricsVerticle;
import org.dynabot.subscription.SubscriptionTree;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * Thread-safe bounded LRU cache for retained MQTT messages.
 * Enforces maximum entry count, maximum total payload bytes, and optional per-entry TTL.
 */
@Slf4j
public class BoundedRetainCache {

    public static final int DEFAULT_MAX_ENTRIES = 10000;
    public static final long DEFAULT_MAX_PAYLOAD_BYTES = 64L * 1024L * 1024L;
    public static final long DEFAULT_TTL_SECONDS = 86400L;

    private final int maxEntries;
    private final long maxPayloadBytes;
    private final long ttlMillis;
    private final LongSupplier clockMillis;
    private final LinkedHashMap<String, RetainedMessage> cache;
    private long currentPayloadBytes = 0L;

    public BoundedRetainCache(int maxEntries, long maxPayloadBytes, long ttlSeconds) {
        this(maxEntries, maxPayloadBytes, ttlSeconds, System::currentTimeMillis);
    }

    BoundedRetainCache(int maxEntries, long maxPayloadBytes, long ttlSeconds, LongSupplier clockMillis) {
        this.maxEntries = Math.max(1, maxEntries);
        this.maxPayloadBytes = Math.max(1L, maxPayloadBytes);
        this.ttlMillis = ttlSeconds > 0 ? ttlSeconds * 1000L : 0L;
        this.clockMillis = clockMillis != null ? clockMillis : System::currentTimeMillis;
        // accessOrder=true enables LRU ordering on get() and put()
        this.cache = new LinkedHashMap<>(16, 0.75f, true);
    }

    /**
     * Insert or update a retained message in the cache.
     *
     * @return true if stored, false if rejected because its payload alone exceeds maxPayloadBytes
     */
    public synchronized boolean put(String topic, RetainedMessage message) {
        if (topic == null || message == null) {
            return false;
        }
        long payloadSize = payloadSize(message);
        if (payloadSize > maxPayloadBytes) {
            MetricsVerticle.incrementRetainEvictions();
            log.warn("Retained message for topic {} ({} bytes) exceeds maxPayloadBytes ({}); skipping cache",
                    topic, payloadSize, maxPayloadBytes);
            return false;
        }

        evictExpiredLocked(clockMillis.getAsLong());

        RetainedMessage previous = cache.put(topic, message);
        if (previous != null) {
            currentPayloadBytes -= payloadSize(previous);
        }
        currentPayloadBytes += payloadSize;

        evictOverflowLocked();
        return true;
    }

    /**
     * Get a retained message by exact topic, promoting it in LRU order.
     */
    public synchronized RetainedMessage get(String topic) {
        if (topic == null) {
            return null;
        }
        RetainedMessage message = cache.get(topic);
        if (message == null) {
            return null;
        }
        if (isExpired(message, clockMillis.getAsLong())) {
            cache.remove(topic);
            currentPayloadBytes = Math.max(0L, currentPayloadBytes - payloadSize(message));
            MetricsVerticle.incrementRetainEvictions();
            return null;
        }
        return message;
    }

    /**
     * Remove a retained message by exact topic.
     */
    public synchronized RetainedMessage remove(String topic) {
        if (topic == null) {
            return null;
        }
        RetainedMessage removed = cache.remove(topic);
        if (removed != null) {
            currentPayloadBytes = Math.max(0L, currentPayloadBytes - payloadSize(removed));
        }
        return removed;
    }

    /**
     * Remove all retained messages from the local cache and reset payload byte accounting.
     */
    public synchronized void clear() {
        cache.clear();
        currentPayloadBytes = 0L;
    }

    /**
     * Return all non-expired retained messages matching the given MQTT topic filter.
     */
    public synchronized List<RetainedMessage> getMatching(String topicFilter) {
        List<RetainedMessage> result = new ArrayList<>();
        if (topicFilter == null || topicFilter.isEmpty()) {
            return result;
        }
        long now = clockMillis.getAsLong();
        evictExpiredLocked(now);

        for (RetainedMessage message : cache.values()) {
            if (SubscriptionTree.topicMatches(topicFilter, message.getTopic())) {
                result.add(message);
            }
        }
        return result;
    }

    /**
     * Return all non-expired retained messages whose topic starts with the given prefix,
     * sorted lexicographically by topic for deterministic cursor pagination.
     */
    public synchronized List<RetainedMessage> listByPrefix(String prefix) {
        evictExpiredLocked(clockMillis.getAsLong());
        String normalizedPrefix = prefix != null ? prefix : "";
        List<RetainedMessage> result = new ArrayList<>();
        for (RetainedMessage message : cache.values()) {
            if (message != null && message.getTopic() != null
                    && (normalizedPrefix.isEmpty() || message.getTopic().startsWith(normalizedPrefix))) {
                result.add(message);
            }
        }
        result.sort((a, b) -> a.getTopic().compareTo(b.getTopic()));
        return result;
    }

    public synchronized int size() {
        evictExpiredLocked(clockMillis.getAsLong());
        return cache.size();
    }

    public synchronized long getCurrentPayloadBytes() {
        evictExpiredLocked(clockMillis.getAsLong());
        return currentPayloadBytes;
    }

    public int getMaxEntries() {
        return maxEntries;
    }

    public long getMaxPayloadBytes() {
        return maxPayloadBytes;
    }

    public long getTtlSeconds() {
        return ttlMillis / 1000L;
    }

    private void evictOverflowLocked() {
        Iterator<Map.Entry<String, RetainedMessage>> it = cache.entrySet().iterator();
        while (it.hasNext() && (cache.size() > maxEntries || currentPayloadBytes > maxPayloadBytes)) {
            Map.Entry<String, RetainedMessage> eldest = it.next();
            it.remove();
            long evictedBytes = payloadSize(eldest.getValue());
            currentPayloadBytes = Math.max(0L, currentPayloadBytes - evictedBytes);
            MetricsVerticle.incrementRetainEvictions();
            log.debug("Evicted LRU retained message for topic {} ({} bytes; size={}/{}, bytes={}/{})",
                    eldest.getKey(), evictedBytes, cache.size(), maxEntries, currentPayloadBytes, maxPayloadBytes);
        }
    }

    private void evictExpiredLocked(long nowMillis) {
        if (ttlMillis <= 0L || cache.isEmpty()) {
            return;
        }
        Iterator<Map.Entry<String, RetainedMessage>> it = cache.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, RetainedMessage> entry = it.next();
            if (isExpired(entry.getValue(), nowMillis)) {
                it.remove();
                currentPayloadBytes = Math.max(0L, currentPayloadBytes - payloadSize(entry.getValue()));
                MetricsVerticle.incrementRetainEvictions();
                log.debug("Evicted expired retained message for topic {}", entry.getKey());
            }
        }
    }

    private boolean isExpired(RetainedMessage message, long nowMillis) {
        if (ttlMillis <= 0L || message == null || message.getTimestamp() <= 0L) {
            return false;
        }
        return (nowMillis - message.getTimestamp()) >= ttlMillis;
    }

    private static long payloadSize(RetainedMessage message) {
        if (message == null || message.getPayload() == null) {
            return 0L;
        }
        return message.getPayload().length;
    }
}
