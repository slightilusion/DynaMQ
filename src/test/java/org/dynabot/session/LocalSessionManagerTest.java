package org.dynabot.session;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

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

    @Test
    void enforcesOwnershipOnRestoreAndCleanSessionReplacement() {
        ClientSession ownerSession = sessionManager.createSession("owned-client", false, "alice").result();
        assertNotNull(ownerSession);
        assertEquals("alice", ownerSession.getUsername());
        ownerSession.addSubscription("alice/telemetry", 1);
        sessionManager.updateSession(ownerSession);

        // Another user cannot restore the session
        io.vertx.core.Future<ClientSession> bobRestore = sessionManager.createSession("owned-client", false, "bob");
        assertTrue(bobRestore.failed());
        assertInstanceOf(SessionOwnershipException.class, bobRestore.cause());

        // Another user cannot wipe the session with cleanSession=true
        io.vertx.core.Future<ClientSession> bobClean = sessionManager.createSession("owned-client", true, "bob");
        assertTrue(bobClean.failed());
        assertInstanceOf(SessionOwnershipException.class, bobClean.cause());

        // Original session remains intact
        ClientSession stillAlice = sessionManager.getSession("owned-client").result().orElseThrow();
        assertEquals("alice", stillAlice.getUsername());
        assertEquals(1, stillAlice.getSubscriptions().get("alice/telemetry"));

        // Owner can restore
        ClientSession aliceRestored = sessionManager.createSession("owned-client", false, "alice").result();
        assertTrue(aliceRestored.isRestored());
        assertEquals("alice", aliceRestored.getUsername());
        assertEquals(1, aliceRestored.getSubscriptions().get("alice/telemetry"));

        // Owner can replace with cleanSession=true
        ClientSession aliceClean = sessionManager.createSession("owned-client", true, "alice").result();
        assertFalse(aliceClean.isRestored());
        assertEquals("alice", aliceClean.getUsername());
        assertTrue(aliceClean.getSubscriptions().isEmpty());
        assertEquals(1L, sessionManager.getSessionCount().result());
    }

    @Test
    void rejectsLegacyUnownedSessionAndBlankOwnerWhenEnforced() {
        // Seed legacy session with null username
        ClientSession legacy = sessionManager.createSession("legacy-client", false).result();
        assertNull(legacy.getUsername());
        legacy.addSubscription("legacy/topic", 1);

        io.vertx.core.Future<ClientSession> claimRestore = sessionManager.createSession("legacy-client", false, "alice");
        assertTrue(claimRestore.failed());
        assertInstanceOf(SessionOwnershipException.class, claimRestore.cause());

        io.vertx.core.Future<ClientSession> claimClean = sessionManager.createSession("legacy-client", true, "alice");
        assertTrue(claimClean.failed());
        assertInstanceOf(SessionOwnershipException.class, claimClean.cause());

        // Blank or null requesting username rejected when ownership is enforced
        assertInstanceOf(SessionOwnershipException.class,
                sessionManager.createSession("new-client", true, "").cause());
        assertInstanceOf(SessionOwnershipException.class,
                sessionManager.createSession("new-client", true, "   ").cause());
        assertInstanceOf(SessionOwnershipException.class,
                sessionManager.createSession("new-client", true, null).cause());
    }

    @Test
    void concurrentConnectRaceAllowsOnlySingleOwnerAtomically() throws Exception {
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            for (int round = 0; round < 20; round++) {
                String clientId = "race-client-" + round;
                CountDownLatch ready = new CountDownLatch(threads);
                CountDownLatch start = new CountDownLatch(1);
                AtomicInteger aliceWins = new AtomicInteger();
                AtomicInteger bobWins = new AtomicInteger();
                AtomicInteger ownershipRejects = new AtomicInteger();

                List<Future<?>> futures = new ArrayList<>();
                for (int i = 0; i < threads; i++) {
                    final String user = (i % 2 == 0) ? "alice" : "bob";
                    final boolean clean = (i % 4 == 0);
                    futures.add(pool.submit(() -> {
                        ready.countDown();
                        try {
                            start.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                        io.vertx.core.Future<ClientSession> res = sessionManager.createSession(clientId, clean, user);
                        if (res.succeeded()) {
                            if ("alice".equals(user)) {
                                aliceWins.incrementAndGet();
                            } else {
                                bobWins.incrementAndGet();
                            }
                        } else if (res.cause() instanceof SessionOwnershipException) {
                            ownershipRejects.incrementAndGet();
                        }
                    }));
                }

                assertTrue(ready.await(5, TimeUnit.SECONDS));
                start.countDown();
                for (Future<?> f : futures) {
                    f.get(5, TimeUnit.SECONDS);
                }

                // Exactly one of alice or bob could own clientId, never both
                assertTrue((aliceWins.get() > 0 && bobWins.get() == 0)
                                || (bobWins.get() > 0 && aliceWins.get() == 0),
                        "Both users succeeded for " + clientId + ": alice=" + aliceWins.get() + ", bob=" + bobWins.get());
                assertEquals(threads / 2, ownershipRejects.get(),
                        "All requests from the non-owning user must be rejected");
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
