package org.dynabot.session;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class LocalSessionManagerTest {

    private LocalSessionManager sessionManager;

    @BeforeEach
    void setUp() {
        sessionManager = new LocalSessionManager();
    }

    @Test
    void createsAndRetrievesCleanSession() {
        ClientSession session = sessionManager.createSession("client-1", true).result();

        assertNotNull(session);
        assertEquals("client-1", session.getClientId());
        assertTrue(session.isCleanSession());
        assertEquals(1L, sessionManager.getSessionCount().result());

        Optional<ClientSession> fetched = sessionManager.getSession("client-1").result();
        assertTrue(fetched.isPresent());
        assertEquals("client-1", fetched.get().getClientId());
    }

    @Test
    void restoresPersistentSessionAndReplacesOnCleanSession() {
        ClientSession persistent = sessionManager.createSession("client-2", false).result();
        persistent.addSubscription("sensors/+/temp", 1);
        persistent.setNodeId("node-a");
        sessionManager.updateSession(persistent);

        ClientSession restored = sessionManager.createSession("client-2", false).result();
        assertTrue(restored.isRestored());
        assertEquals(persistent.getClientId(), restored.getClientId());
        assertEquals(1, restored.getSubscriptions().get("sensors/+/temp"));
        assertEquals(Optional.of("node-a"), sessionManager.getClientNode("client-2").result());

        ClientSession fresh = sessionManager.createSession("client-2", true).result();
        assertNotSame(persistent, fresh);
        assertTrue(fresh.getSubscriptions().isEmpty());
    }

    @Test
    void removesSessionAndTracksCount() {
        sessionManager.createSession("client-3", true);
        assertEquals(1L, sessionManager.getSessionCount().result());

        sessionManager.removeSession("client-3", true);
        assertEquals(0L, sessionManager.getSessionCount().result());
        assertTrue(sessionManager.getSession("client-3").result().isEmpty());
        assertTrue(sessionManager.getClientNode("client-3").result().isEmpty());
        assertFalse(sessionManager.isClientConnected("client-3").result());
    }

    @Test
    void forceDisconnectHandlesMissingOrNullEndpointGracefully() {
        sessionManager.createSession("client-4", true);
        assertTrue(sessionManager.forceDisconnect("client-4").succeeded());
        assertTrue(sessionManager.forceDisconnect("unknown-client").succeeded());
    }
}
