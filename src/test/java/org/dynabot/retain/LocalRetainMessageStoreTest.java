package org.dynabot.retain;

import io.vertx.core.buffer.Buffer;
import org.dynabot.metrics.MetricsVerticle;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class LocalRetainMessageStoreTest {

    private LocalRetainMessageStore store;

    @BeforeEach
    void setUp() {
        MetricsVerticle.resetInMemoryMetrics();
        store = new LocalRetainMessageStore();
    }

    @Test
    void storesRetrievesAndOverwritesRetainedMessages() {
        store.store("home/livingroom/temp", Buffer.buffer("21.5"), 1);
        assertEquals(1, store.getRetainCount());

        Optional<RetainedMessage> fetched = store.get("home/livingroom/temp").result();
        assertTrue(fetched.isPresent());
        assertEquals("21.5", fetched.get().getPayloadAsBuffer().toString());
        assertEquals(1, fetched.get().getQos());

        store.store("home/livingroom/temp", Buffer.buffer("22.0"), 2);
        assertEquals(1, store.getRetainCount());
        assertEquals("22.0", store.get("home/livingroom/temp").result().orElseThrow().getPayloadAsBuffer().toString());
        assertEquals(2, store.get("home/livingroom/temp").result().orElseThrow().getQos());
    }

    @Test
    void clearsRetainedMessageOnEmptyPayloadOrRemove() {
        store.store("home/kitchen/light", Buffer.buffer("ON"), 0);
        assertEquals(1, store.getRetainCount());

        store.store("home/kitchen/light", Buffer.buffer(), 0);
        assertEquals(0, store.getRetainCount());
        assertTrue(store.get("home/kitchen/light").result().isEmpty());

        store.store("home/kitchen/fan", Buffer.buffer("LOW"), 1);
        store.remove("home/kitchen/fan");
        assertEquals(0, store.getRetainCount());
    }

    @Test
    void matchesWildcardTopicFilters() {
        store.store("factory/line1/temp", Buffer.buffer("45"), 1);
        store.store("factory/line2/temp", Buffer.buffer("48"), 1);
        store.store("factory/line1/humidity", Buffer.buffer("60"), 0);
        store.store("office/floor1/temp", Buffer.buffer("22"), 0);

        List<RetainedMessage> singleLevel = store.getMatching("factory/+/temp").result();
        assertEquals(2, singleLevel.size());

        List<RetainedMessage> multiLevel = store.getMatching("factory/#").result();
        assertEquals(3, multiLevel.size());

        List<RetainedMessage> exact = store.getMatching("office/floor1/temp").result();
        assertEquals(1, exact.size());
        assertEquals("22", exact.get(0).getPayloadAsBuffer().toString());
    }

    @Test
    void evictsLeastRecentlyUsedEntriesWhenMaxEntriesExceeded() {
        LocalRetainMessageStore bounded = new LocalRetainMessageStore(2, 1024L, 0L);
        bounded.store("a/1", Buffer.buffer("v1"), 0);
        bounded.store("a/2", Buffer.buffer("v2"), 0);

        // Touch a/1 so a/2 becomes LRU
        assertTrue(bounded.get("a/1").result().isPresent());

        bounded.store("a/3", Buffer.buffer("v3"), 0);

        assertEquals(2, bounded.getRetainCount());
        assertTrue(bounded.get("a/1").result().isPresent());
        assertTrue(bounded.get("a/2").result().isEmpty(), "LRU entry a/2 should be evicted");
        assertTrue(bounded.get("a/3").result().isPresent());
        assertEquals(1L, MetricsVerticle.getRetainEvictions());
    }

    @Test
    void evictsEntriesWhenPayloadByteBudgetExceededAndRejectsOversizedPayload() {
        LocalRetainMessageStore bounded = new LocalRetainMessageStore(10, 10L, 0L);
        bounded.store("b/1", Buffer.buffer("12345"), 0);
        bounded.store("b/2", Buffer.buffer("67890"), 0);
        assertEquals(2, bounded.getRetainCount());

        // Storing 6 bytes must evict b/1 (5 bytes) and b/2 (5 bytes) to fit <= 10 bytes
        bounded.store("b/3", Buffer.buffer("abcdef"), 0);
        assertTrue(bounded.get("b/3").result().isPresent());
        assertTrue(bounded.get("b/1").result().isEmpty());
        assertTrue(MetricsVerticle.getRetainEvictions() >= 1);

        long evictionsBeforeOversize = MetricsVerticle.getRetainEvictions();
        bounded.store("b/oversize", Buffer.buffer("0123456789ABCDEF"), 0);
        assertTrue(bounded.get("b/oversize").result().isEmpty(),
                "Single payload exceeding maxPayloadBytes must not be stored");
        assertEquals(evictionsBeforeOversize + 1, MetricsVerticle.getRetainEvictions());
    }

    @Test
    void expiresRetainedMessagesAfterTtl() {
        AtomicLong now = new AtomicLong(1_000_000L);
        LocalRetainMessageStore ttlStore = new LocalRetainMessageStore(10, 1024L, 10L, now::get);

        ttlStore.store("ttl/topic", Buffer.buffer("hello"), 1);
        assertTrue(ttlStore.get("ttl/topic").result().isPresent());
        assertEquals(1, ttlStore.getMatching("ttl/#").result().size());

        now.addAndGet(11_000L);
        assertTrue(ttlStore.get("ttl/topic").result().isEmpty(), "Expired entry should not be returned by get");
        assertTrue(ttlStore.getMatching("ttl/#").result().isEmpty(), "Expired entry should not be returned by getMatching");
        assertTrue(MetricsVerticle.getRetainEvictions() >= 1);
    }
}
