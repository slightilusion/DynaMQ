package org.dynabot.session;

import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.mqtt.MqttEndpoint;
import lombok.extern.slf4j.Slf4j;

import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Local in-memory session manager.
 * Used when Redis is not available or for single-node deployments.
 */
@Slf4j
public class LocalSessionManager implements SessionManager {

    private final ConcurrentHashMap<String, ClientSession> sessions = new ConcurrentHashMap<>();
    private final AtomicLong sessionCount = new AtomicLong(0);

    @Override
    public Future<ClientSession> createSession(String clientId, boolean cleanSession,
            String ownerUsername, boolean enforceOwnership) {
        if (enforceOwnership && (ownerUsername == null || ownerUsername.isBlank())) {
            log.warn("Rejecting session creation for clientId={}: missing authenticated owner username", clientId);
            return Future.failedFuture(new SessionOwnershipException(
                    clientId, ownerUsername,
                    "Authenticated username is required to claim session for clientId=" + clientId));
        }

        AtomicReference<SessionOwnershipException> ownershipError = new AtomicReference<>();
        AtomicReference<ClientSession> resultRef = new AtomicReference<>();

        sessions.compute(clientId, (key, existingSession) -> {
            if (existingSession != null) {
                if (enforceOwnership) {
                    String existingOwner = existingSession.getUsername();
                    if (existingOwner == null || existingOwner.isBlank() || !existingOwner.equals(ownerUsername)) {
                        log.warn("Session ownership mismatch for clientId={} requestingUser={}",
                                clientId, ownerUsername);
                        ownershipError.set(new SessionOwnershipException(
                                clientId, ownerUsername,
                                "Session for clientId=" + clientId + " is owned by another user"));
                        return existingSession;
                    }
                }

                if (cleanSession) {
                    // Clean session requested by valid owner (or unauthenticated mode): replace in-place
                    ClientSession fresh = buildNewSession(clientId, true, ownerUsername);
                    resultRef.set(fresh);
                    log.debug("Replaced existing session with clean session for client: {} (connectionId={})",
                            clientId, fresh.getConnectionId());
                    return fresh;
                } else {
                    // Restore existing session into a distinct instance with a fresh connectionId epoch
                    // so takeover guards (localSessions.remove(clientId, oldSession)) never match the new session
                    existingSession.ensureInitialized();
                    Set<Integer> restoredInboundQoS2 = ConcurrentHashMap.newKeySet();
                    restoredInboundQoS2.addAll(existingSession.getInboundQoS2());
                    ConcurrentLinkedQueue<ClientSession.QueuedMessage> restoredQueue =
                            new ConcurrentLinkedQueue<>(existingSession.getPendingQueue());
                    String resolvedOwner = enforceOwnership
                            ? existingSession.getUsername()
                            : (ownerUsername != null ? ownerUsername : existingSession.getUsername());
                    ClientSession restoredSession = ClientSession.builder()
                            .clientId(clientId)
                            .username(resolvedOwner)
                            .cleanSession(false)
                            .connectionId(UUID.randomUUID().toString())
                            .connectedAt(Instant.now())
                            .lastActivityAt(Instant.now())
                            .nodeId(existingSession.getNodeId())
                            .verticleId(existingSession.getVerticleId())
                            .subscriptions(new ConcurrentHashMap<>(existingSession.getSubscriptions()))
                            .pendingQoS1(new ConcurrentHashMap<>(existingSession.getPendingQoS1()))
                            .pendingQoS2(new ConcurrentHashMap<>(existingSession.getPendingQoS2()))
                            .inboundQoS2(restoredInboundQoS2)
                            .pendingQueue(restoredQueue)
                            .messageIdCounter(existingSession.getMessageIdCounter())
                            .sequenceCounter(existingSession.getSequenceCounter())
                            .restored(true)
                            .build();
                    restoredSession.ensureInitialized();
                    resultRef.set(restoredSession);
                    log.debug("Restored existing session for client: {} (connectionId={})",
                            clientId, restoredSession.getConnectionId());
                    return restoredSession;
                }
            }

            // Create new session
            ClientSession session = buildNewSession(clientId, cleanSession, ownerUsername);
            sessionCount.incrementAndGet();
            resultRef.set(session);
            log.debug("Created new session for client: {} (connectionId={})", clientId, session.getConnectionId());
            return session;
        });

        SessionOwnershipException error = ownershipError.get();
        if (error != null) {
            return Future.failedFuture(error);
        }
        return Future.succeededFuture(resultRef.get());
    }

    private ClientSession buildNewSession(String clientId, boolean cleanSession, String ownerUsername) {
        return ClientSession.builder()
                .clientId(clientId)
                .username(ownerUsername)
                .cleanSession(cleanSession)
                .connectionId(UUID.randomUUID().toString())
                .restored(false)
                .connectedAt(Instant.now())
                .lastActivityAt(Instant.now())
                .subscriptions(new ConcurrentHashMap<>())
                .pendingQoS1(new ConcurrentHashMap<>())
                .pendingQoS2(new ConcurrentHashMap<>())
                .build();
    }

    @Override
    public Future<Optional<ClientSession>> getSession(String clientId) {
        return Future.succeededFuture(Optional.ofNullable(sessions.get(clientId)));
    }

    @Override
    public Future<Void> updateSession(ClientSession session) {
        sessions.put(session.getClientId(), session);
        return Future.succeededFuture();
    }

    @Override
    public Future<Void> disconnectSession(ClientSession session) {
        session.setEndpoint(null);
        if (session.isCleanSession()) {
            return removeSession(session.getClientId(), true);
        }
        // Only update if this session has not been superseded by a newer epoch
        sessions.compute(session.getClientId(), (k, existing) -> {
            if (existing == null || existing == session
                    || (session.getConnectionId() != null && session.getConnectionId().equals(existing.getConnectionId()))) {
                return session;
            }
            return existing;
        });
        return Future.succeededFuture();
    }

    @Override
    public Future<Void> removeSession(String clientId, boolean permanent) {
        if (permanent) {
            ClientSession removed = sessions.remove(clientId);
            if (removed != null) {
                sessionCount.decrementAndGet();
                log.debug("Removed session for client: {} (permanent: true)", clientId);
            }
        } else {
            ClientSession session = sessions.get(clientId);
            if (session != null) {
                session.setEndpoint(null);
                log.debug("Marked local session disconnected for client: {} (permanent: false)", clientId);
            }
        }
        return Future.succeededFuture();
    }

    @Override
    public Future<Boolean> isClientConnected(String clientId) {
        ClientSession session = sessions.get(clientId);
        return Future.succeededFuture(session != null && session.isConnected());
    }

    @Override
    public Future<Optional<String>> getClientNode(String clientId) {
        ClientSession session = sessions.get(clientId);
        if (session != null) {
            return Future.succeededFuture(Optional.ofNullable(session.getNodeId()));
        }
        return Future.succeededFuture(Optional.empty());
    }

    @Override
    public Future<Void> forceDisconnect(String clientId) {
        ClientSession session = sessions.get(clientId);
        if (session != null && session.getEndpoint() != null) {
            Promise<Void> promise = Promise.promise();
            session.runOnContext(() -> {
                try {
                    MqttEndpoint ep = session.getEndpoint();
                    if (ep != null && ep.isConnected()) {
                        ep.close();
                    }
                } catch (Exception e) {
                    log.warn("Error closing endpoint for {}", clientId, e);
                } finally {
                    promise.tryComplete();
                }
            });
            return promise.future();
        }
        return Future.succeededFuture();
    }

    @Override
    public Future<Long> getSessionCount() {
        return Future.succeededFuture(sessionCount.get());
    }
}
