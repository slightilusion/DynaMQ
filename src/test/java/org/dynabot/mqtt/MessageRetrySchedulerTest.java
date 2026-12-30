package org.dynabot.mqtt;

import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.dynabot.config.AppConfig;
import org.dynabot.mqtt.delivery.OutboundMessageDelivery;
import org.dynabot.mqtt.retry.MessageRetryScheduler;
import org.dynabot.session.ClientSession;
import org.dynabot.session.LocalSessionManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(VertxExtension.class)
class MessageRetrySchedulerTest {

    private AppConfig retryConfig(long retryIntervalMs, int maxRetries, int maxInflight) {
        JsonObject mqtt = new JsonObject()
                .put("retry-interval-ms", retryIntervalMs)
                .put("max-retries", maxRetries)
                .put("max-inflight-messages", maxInflight)
                .put("max-queued-messages", 100);
        return new AppConfig(org.dynabot.TestConfigs.withTestSecurity(new JsonObject().put("dynamq", new JsonObject()
                .put("mqtt", mqtt)
                .put("redis", new JsonObject().put("enabled", false)))));
    }

    @Test
    void periodicTimerRetriesQoS1PublishWithDupTrueAndDrainsQueueAfterMaxRetries(Vertx vertx, VertxTestContext ctx) {
        LocalSessionManager sessionManager = new LocalSessionManager();
        AppConfig config = retryConfig(50L, 2, 1);
        OutboundMessageDelivery delivery = new OutboundMessageDelivery(sessionManager, config);

        TestMqttEndpoint ep = new TestMqttEndpoint("retry-qos1", false);
        ClientSession session = ClientSession.builder()
                .clientId("retry-qos1")
                .cleanSession(false)
                .endpoint(ep.endpoint())
                .build();

        ConcurrentHashMap<String, ClientSession> activeSessions = new ConcurrentHashMap<>();
        activeSessions.put(session.getClientId(), session);

        // Send 2 QoS 1 messages with inflight window=1 (first sent, second queued)
        delivery.deliver(session, "alerts/1", Buffer.buffer("first"), 1, false);
        delivery.deliver(session, "alerts/2", Buffer.buffer("second"), 1, false);

        assertEquals(1, ep.sentPublishes.size());
        assertFalse(ep.sentPublishes.get(0).dup());
        assertEquals(1, session.getPendingQueue().size());

        MessageRetryScheduler scheduler = new MessageRetryScheduler(
                vertx, sessionManager, config, activeSessions::values, delivery);
        scheduler.start();

        // Wait enough time for 2 retries + 1 expiry drop (~350ms)
        vertx.setTimer(350L, id -> {
            scheduler.stop();
            ctx.verify(() -> {
                // First message sent initially (dup=false) + 2 retries (dup=true)
                long firstMsgDupRetries = ep.sentPublishes.stream()
                        .filter(p -> p.topic().equals("alerts/1") && p.dup())
                        .count();
                assertEquals(2, firstMsgDupRetries, "Should retry QoS 1 PUBLISH with DUP=1 exactly maxRetries times");

                // After maxRetries expired, first message was dropped and queued alerts/2 was drained
                boolean secondSent = ep.sentPublishes.stream()
                        .anyMatch(p -> p.topic().equals("alerts/2") && !p.dup());
                assertTrue(secondSent, "Queued message should be drained after expired inflight message is dropped");
            });
            ctx.completeNow();
        });
    }

    @Test
    void retriesQoS2PublishWhenWaitPubrecAndPubrelWhenPubrecReceived(Vertx vertx) {
        LocalSessionManager sessionManager = new LocalSessionManager();
        AppConfig config = retryConfig(50L, 2, 10);
        OutboundMessageDelivery delivery = new OutboundMessageDelivery(sessionManager, config);

        TestMqttEndpoint ep = new TestMqttEndpoint("retry-qos2", false);
        ClientSession session = ClientSession.builder()
                .clientId("retry-qos2")
                .cleanSession(false)
                .endpoint(ep.endpoint())
                .build();

        // Send QoS 2 message -> WAIT_PUBREC
        delivery.deliver(session, "telemetry/1", Buffer.buffer("payload"), 2, false);
        assertEquals(1, ep.sentPublishes.size());
        int msgId = ep.sentPublishes.get(0).messageId();

        ClientSession.PendingMessage pending = session.getPendingQoS2().get(msgId);
        assertNotNull(pending);
        assertEquals(ClientSession.DeliveryState.WAIT_PUBREC, pending.getState());

        // Age sentAt past retryIntervalMs and run retry -> should resend PUBLISH (DUP=1)
        pending.setSentAt(Instant.now().minusMillis(100));
        MessageRetryScheduler scheduler = new MessageRetryScheduler(
                vertx, sessionManager, config, () -> List.of(session), delivery);
        scheduler.processRetries();

        assertEquals(2, ep.sentPublishes.size());
        assertTrue(ep.sentPublishes.get(1).dup());
        assertEquals(msgId, ep.sentPublishes.get(1).messageId());
        assertTrue(ep.sentPubrels.isEmpty());

        // Transition to PUBREC_RECEIVED (simulating PUBREC arrival)
        pending.setState(ClientSession.DeliveryState.PUBREC_RECEIVED);
        pending.setRetryCount(0);
        pending.setSentAt(Instant.now().minusMillis(100));

        // Next retry cycle should resend PUBREL, not PUBLISH
        scheduler.processRetries();
        assertEquals(2, ep.sentPublishes.size());
        assertEquals(List.of(msgId), ep.sentPubrels);
        assertEquals(1, pending.getRetryCount());
    }
}
