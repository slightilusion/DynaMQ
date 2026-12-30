package org.dynabot.session;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.dynabot.retain.RetainedMessage;
import org.dynabot.util.JsonUtils;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class JsonDeserializationTest {

    private final ObjectMapper mapper = JsonUtils.getMapper();

    @Test
    void clientSessionRoundTripWithAllNestedObjects() throws Exception {
        ConcurrentHashMap<String, Integer> subs = new ConcurrentHashMap<>();
        subs.put("sensors/+/temp", 1);
        subs.put("alerts/#", 2);

        ConcurrentHashMap<Integer, ClientSession.PendingMessage> pending1 = new ConcurrentHashMap<>();
        pending1.put(42, ClientSession.PendingMessage.builder()
                .messageId(42)
                .topic("sensors/1/temp")
                .payload("23.5".getBytes(StandardCharsets.UTF_8))
                .qos(1)
                .sentAt(Instant.ofEpochMilli(1700000000000L))
                .retryCount(1)
                .build());

        ClientSession original = ClientSession.builder()
                .clientId("device-001")
                .username("iot-user")
                .cleanSession(false)
                .keepAliveSeconds(60)
                .connectionId("epoch-123")
                .connectedAt(Instant.ofEpochMilli(1700000001000L))
                .lastActivityAt(Instant.ofEpochMilli(1700000002000L))
                .nodeId("node-1")
                .verticleId("vert-1")
                .subscriptions(subs)
                .willMessage(ClientSession.WillMessage.builder()
                        .topic("devices/device-001/status")
                        .payload("offline".getBytes(StandardCharsets.UTF_8))
                        .qos(1)
                        .retain(true)
                        .build())
                .pendingQoS1(pending1)
                .messageIdCounter(new AtomicInteger(99))
                .build();

        String json = mapper.writeValueAsString(original);
        JsonNode tree = mapper.readTree(json);

        // Computed/transient getters must not leak into JSON
        assertFalse(tree.has("subscriptionTopics"));
        assertFalse(tree.has("connected"));
        assertFalse(tree.has("endpoint"));
        assertFalse(tree.has("restored"));

        ClientSession restored = mapper.readValue(json, ClientSession.class);
        assertEquals("device-001", restored.getClientId());
        assertEquals("iot-user", restored.getUsername());
        assertFalse(restored.isCleanSession());
        assertEquals(60, restored.getKeepAliveSeconds());
        assertEquals("epoch-123", restored.getConnectionId());
        assertEquals("node-1", restored.getNodeId());
        assertEquals(2, restored.getSubscriptions().size());
        assertEquals(1, restored.getSubscriptions().get("sensors/+/temp"));
        assertEquals(2, restored.getSubscriptions().get("alerts/#"));

        assertNotNull(restored.getWillMessage());
        assertEquals("devices/device-001/status", restored.getWillMessage().getTopic());
        assertArrayEquals("offline".getBytes(StandardCharsets.UTF_8), restored.getWillMessage().getPayload());
        assertEquals(1, restored.getWillMessage().getQos());
        assertTrue(restored.getWillMessage().isRetain());

        assertFalse(tree.has("pendingQoS1"));
        assertTrue(restored.getPendingQoS1().isEmpty());
        assertEquals(99, restored.getMessageIdCounter().get());

        // Verify PendingMessage itself round-trips cleanly (persisted in dedicated Redis inflight hashes)
        String pendingJson = mapper.writeValueAsString(pending1.get(42));
        ClientSession.PendingMessage restoredPending = mapper.readValue(pendingJson, ClientSession.PendingMessage.class);
        assertEquals(42, restoredPending.getMessageId());
        assertEquals("sensors/1/temp", restoredPending.getTopic());
    }

    @Test
    void clientSessionDeserializesWithEmptyCollectionsAndUnknownProperties() throws Exception {
        String json = "{\"clientId\":\"dev-2\",\"cleanSession\":false,\"unknownFutureField\":\"ignored\"}";
        ClientSession restored = mapper.readValue(json, ClientSession.class);

        assertEquals("dev-2", restored.getClientId());
        assertNotNull(restored.getSubscriptions());
        assertTrue(restored.getSubscriptions().isEmpty());
        assertNotNull(restored.getPendingQoS1());
        assertNotNull(restored.getPendingQoS2());
        assertNotNull(restored.getMessageIdCounter());
    }

    @Test
    void retainedMessageRoundTripIgnoresComputedGetters() throws Exception {
        RetainedMessage original = RetainedMessage.builder()
                .topic("home/livingroom/temp")
                .payload("21.8".getBytes(StandardCharsets.UTF_8))
                .qos(1)
                .timestamp(1700000005000L)
                .build();

        String json = mapper.writeValueAsString(original);
        JsonNode tree = mapper.readTree(json);

        assertFalse(tree.has("payloadAsBuffer"));
        assertFalse(tree.has("empty"));

        RetainedMessage restored = mapper.readValue(json, RetainedMessage.class);
        assertEquals("home/livingroom/temp", restored.getTopic());
        assertArrayEquals("21.8".getBytes(StandardCharsets.UTF_8), restored.getPayload());
        assertEquals(1, restored.getQos());
        assertEquals(1700000005000L, restored.getTimestamp());
        assertEquals("21.8", restored.getPayloadAsBuffer().toString());
        assertFalse(restored.isEmpty());
    }

    @Test
    void offlineMessageRoundTrip() throws Exception {
        OfflineMessage original = OfflineMessage.builder()
                .topic("orders/new")
                .payload("{\"id\":7}".getBytes(StandardCharsets.UTF_8))
                .qos(2)
                .retain(false)
                .timestamp(1700000009000L)
                .build();

        String json = mapper.writeValueAsString(original);
        JsonNode tree = mapper.readTree(json);
        assertFalse(tree.has("payloadAsBuffer"));

        OfflineMessage restored = mapper.readValue(json, OfflineMessage.class);
        assertEquals("orders/new", restored.getTopic());
        assertEquals("{\"id\":7}", restored.getPayloadAsBuffer().toString());
        assertEquals(2, restored.getQos());
        assertFalse(restored.isRetain());
    }
}
