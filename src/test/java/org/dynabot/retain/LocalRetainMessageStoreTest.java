package org.dynabot.retain;

import io.vertx.core.buffer.Buffer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class LocalRetainMessageStoreTest {

    private LocalRetainMessageStore store;

    @BeforeEach
    void setUp() {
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
}
