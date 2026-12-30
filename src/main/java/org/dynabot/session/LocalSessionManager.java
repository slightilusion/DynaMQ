package org.dynabot.session;

import io.vertx.core.Future;
import lombok.extern.slf4j.Slf4j;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Local in-memory session manager.
 * Used when Redis is not available or for single-node deployments.
 */
@Slf4j
public class LocalSessionManager implements SessionManager {

    private final ConcurrentHashMap<String, ClientSession> sessions = new ConcurrentHashMap<>();
    private final AtomicLong sessionCount = new AtomicLong(0);

    @Override
    public Future<ClientSession> createSession(String clientId, boolean cleanSession) {
        // Check if session exists
        ClientSession existingSession = sessions.get(clientId);

        if (existingSession != null) {
            if (cleanSession) {
                // Clean session requested, remove old session
                sessions.remove(clientId);
                sessionCount.decrementAndGet();
                log.debug("Removed existing session for client: {}", clientId);
            } else {
                // Restore existing session into a distinct instance with a fresh connectionId epoch
                // so takeover guards (localSessions.remove(clientId, oldSession)) never match the new session
                ClientSession restoredSession = ClientSession.builder()
                        .clientId(clientId)
                        .username(existingSession.getUsername())
                        .cleanSession(false)
                        .connectionId(UUID.randomUUID().toString())
                        .connectedAt(Instant.now())
                        .lastActivityAt(Instant.now())
                        .nodeId(existingSession.getNodeId())
                        .verticleId(existingSession.getVerticleId())
                        .subscriptions(new ConcurrentHashMap<>(existingSession.getSubscriptions()))
                        .pendingQoS1(new ConcurrentHashMap<>(existingSession.getPendingQoS1()))
                        .pendingQoS2(new ConcurrentHashMap<>(existingSession.getPendingQoS2()))
                        .messageIdCounter(existingSession.getMessageIdCounter())
                        .restored(true)
                        .build();
                sessions.put(clientId, restoredSession);
                log.debug("Restored existing session for client: {} (connectionId={})",
                        clientId, restoredSession.getConnectionId());
                return Future.succeededFuture(restoredSession);
            }
        }

        // Create new session
        ClientSession session = ClientSession.builder()
                .clientId(clientId)
                .cleanSession(cleanSession)
                .connectionId(UUID.randomUUID().toString())
                .connectedAt(Instant.now())
                .lastActivityAt(Instant.now())
                .subscriptions(new ConcurrentHashMap<>())
                .pendingQoS1(new ConcurrentHashMap<>())
                .pendingQoS2(new ConcurrentHashMap<>())
                .build();

        sessions.put(clientId, session);
        sessionCount.incrementAndGet();

        log.debug("Created new session for client: {} (connectionId={})", clientId, session.getConnectionId());
        return Future.succeededFuture(session);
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
        ClientSession removed = sessions.remove(clientId);
        if (removed != null) {
            sessionCount.decrementAndGet();
            log.debug("Removed session for client: {} (permanent: {})", clientId, permanent);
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
            session.getEndpoint().close();
        }
        return Future.succeededFuture();
    }

    @Override
    public Future<Long> getSessionCount() {
        return Future.succeededFuture(sessionCount.get());
    }
}
