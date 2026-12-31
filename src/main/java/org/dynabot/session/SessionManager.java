package org.dynabot.session;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import org.dynabot.config.AppConfig;

import java.util.Collection;
import java.util.Optional;

/**
 * Session Manager Interface.
 * Manages MQTT client sessions across the broker cluster.
 */
public interface SessionManager {

    /**
     * Create a session manager based on configuration
     */
    static SessionManager create(Vertx vertx, AppConfig config) {
        if (config.isRedisEnabled()) {
            return new RedisSessionManager(vertx, config);
        } else {
            return new LocalSessionManager();
        }
    }

    /**
     * Create or restore a session for a client without enforcing ownership
     * (for unauthenticated mode or internal callers).
     *
     * @param clientId     Client identifier
     * @param cleanSession Whether to start with a clean session
     * @return Future containing the session
     */
    default Future<ClientSession> createSession(String clientId, boolean cleanSession) {
        return createSession(clientId, cleanSession, null, false);
    }

    /**
     * Create or restore a session for a client while enforcing ownership against {@code ownerUsername}.
     *
     * @param clientId      Client identifier
     * @param cleanSession  Whether to start with a clean session
     * @param ownerUsername Authenticated owner username
     * @return Future containing the session, or failed with {@link SessionOwnershipException}
     */
    default Future<ClientSession> createSession(String clientId, boolean cleanSession, String ownerUsername) {
        return createSession(clientId, cleanSession, ownerUsername, true);
    }

    /**
     * Create or restore a session for a client with optional ownership enforcement.
     *
     * @param clientId         Client identifier
     * @param cleanSession     Whether to start with a clean session
     * @param ownerUsername    Authenticated owner username to record/verify
     * @param enforceOwnership Whether to enforce session ownership checks
     * @return Future containing the session, or failed with {@link SessionOwnershipException}
     */
    Future<ClientSession> createSession(String clientId, boolean cleanSession,
            String ownerUsername, boolean enforceOwnership);

    /**
     * Verify whether an existing session for {@code clientId} is owned by {@code ownerUsername}.
     * Returns {@code false} if no session exists, if the stored session has a null/blank owner,
     * or if the owner does not match.
     *
     * @param clientId      Client identifier
     * @param ownerUsername Requesting authenticated username
     * @return Future containing true if the existing session is owned by {@code ownerUsername}
     */
    default Future<Boolean> isSessionOwnedBy(String clientId, String ownerUsername) {
        if (ownerUsername == null || ownerUsername.isBlank()) {
            return Future.succeededFuture(false);
        }
        return getSession(clientId).map(optSession ->
                optSession.map(ClientSession::getUsername)
                        .filter(owner -> !owner.isBlank())
                        .map(owner -> owner.equals(ownerUsername))
                        .orElse(false));
    }

    /**
     * Get an existing session
     * 
     * @param clientId Client identifier
     * @return Future containing optional session
     */
    Future<Optional<ClientSession>> getSession(String clientId);

    /**
     * Update session state
     * 
     * @param session Session to update
     * @return Future completing when update is done
     */
    Future<Void> updateSession(ClientSession session);

    /**
     * Persist disconnected session state and release the active connection key
     * (guarded by the session's connectionId epoch token).
     *
     * @param session Session being disconnected
     * @return Future completing when disconnect persistence is done
     */
    default Future<Void> disconnectSession(ClientSession session) {
        session.setEndpoint(null);
        return updateSession(session);
    }

    /**
     * Release the active connection key in the store only if it still belongs
     * to the given connectionId epoch token.
     *
     * @param clientId     Client identifier
     * @param connectionId Connection epoch token
     * @return Future completing when release attempt is done
     */
    default Future<Void> releaseConnection(String clientId, String connectionId) {
        return Future.succeededFuture();
    }

    /**
     * Clear any persisted Last Will and Testament (LWT) entry for the given client
     * only if it still belongs to the given connectionId epoch token.
     *
     * @param clientId     Client identifier
     * @param connectionId Connection epoch token
     * @return Future completing when clear attempt is done
     */
    default Future<Void> clearWillMessage(String clientId, String connectionId) {
        return Future.succeededFuture();
    }

    /**
     * Asynchronously refresh the active connection TTL for a live session
     * (throttled to avoid saturating the backing store).
     *
     * @param session Active client session
     * @return Future completing when refresh finishes or is skipped by throttling
     */
    default Future<Void> refreshConnectionTtl(ClientSession session) {
        return Future.succeededFuture();
    }

    /**
     * Remove a session
     * 
     * @param clientId  Client identifier
     * @param permanent If true, remove even persistent session data
     * @return Future completing when removal is done
     */
    Future<Void> removeSession(String clientId, boolean permanent);

    /**
     * Check if a client is connected (possibly on another node)
     * 
     * @param clientId Client identifier
     * @return Future containing connection status
     */
    Future<Boolean> isClientConnected(String clientId);

    /**
     * Get the node where a client is connected
     * 
     * @param clientId Client identifier
     * @return Future containing optional node ID
     */
    Future<Optional<String>> getClientNode(String clientId);

    /**
     * Disconnect a client (used when same clientId connects elsewhere)
     * 
     * @param clientId Client identifier
     * @return Future completing when disconnect is done
     */
    Future<Void> forceDisconnect(String clientId);

    /**
     * Get total session count
     * 
     * @return Future containing session count
     */
    Future<Long> getSessionCount();

    /**
     * Persist an outbound QoS 1/2 pending message asynchronously.
     */
    default Future<Void> savePendingMessage(String clientId, ClientSession.PendingMessage message) {
        return Future.succeededFuture();
    }

    /**
     * Remove an outbound QoS 1/2 pending message asynchronously.
     */
    default Future<Void> removePendingMessage(String clientId, int qos, int messageId) {
        return Future.succeededFuture();
    }

    /**
     * Persist an inbound QoS 2 packet ID asynchronously.
     */
    default Future<Void> saveInboundQoS2(String clientId, int messageId) {
        return Future.succeededFuture();
    }

    /**
     * Remove an inbound QoS 2 packet ID asynchronously.
     */
    default Future<Void> removeInboundQoS2(String clientId, int messageId) {
        return Future.succeededFuture();
    }

    /**
     * Persist queued outbound QoS 1/2 messages asynchronously.
     */
    default Future<Void> saveQueuedMessages(String clientId, Collection<ClientSession.QueuedMessage> queuedMessages) {
        return Future.succeededFuture();
    }
}
