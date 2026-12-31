package org.dynabot.mqtt.handler;

import io.netty.handler.codec.mqtt.MqttConnectReturnCode;
import io.netty.handler.codec.mqtt.MqttQoS;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.mqtt.MqttEndpoint;
import lombok.extern.slf4j.Slf4j;
import org.dynabot.acl.AclProvider;
import org.dynabot.acl.NoOpAclProvider;
import org.dynabot.auth.AuthProvider;
import org.dynabot.auth.NoOpAuthProvider;
import org.dynabot.config.AppConfig;
import org.dynabot.mqtt.delivery.OutboundMessageDelivery;
import org.dynabot.session.ClientSession;
import org.dynabot.session.OfflineMessage;
import org.dynabot.session.OfflineMessageStore;
import org.dynabot.session.SessionManager;
import org.dynabot.session.SessionOwnershipException;
import org.dynabot.subscription.SubscriptionManager;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Handles MQTT CONNECT messages.
 */
@Slf4j
public class ConnectHandler {

    private final Vertx vertx;
    private final SessionManager sessionManager;
    private final SubscriptionManager subscriptionManager;
    private final AppConfig config;
    private final AuthProvider authProvider;
    private final AclProvider aclProvider;
    private final OutboundMessageDelivery outboundDelivery;
    private final OfflineMessageStore offlineMessageStore;

    public ConnectHandler(Vertx vertx, SessionManager sessionManager,
            SubscriptionManager subscriptionManager, AppConfig config, AuthProvider authProvider) {
        this(vertx, sessionManager, subscriptionManager, config, authProvider, new NoOpAclProvider(), null, null);
    }

    public ConnectHandler(Vertx vertx, SessionManager sessionManager,
            SubscriptionManager subscriptionManager, AppConfig config,
            AuthProvider authProvider, AclProvider aclProvider) {
        this(vertx, sessionManager, subscriptionManager, config, authProvider, aclProvider, null, null);
    }

    public ConnectHandler(Vertx vertx, SessionManager sessionManager,
            SubscriptionManager subscriptionManager, AppConfig config, AuthProvider authProvider,
            OutboundMessageDelivery outboundDelivery) {
        this(vertx, sessionManager, subscriptionManager, config, authProvider, new NoOpAclProvider(), outboundDelivery, null);
    }

    public ConnectHandler(Vertx vertx, SessionManager sessionManager,
            SubscriptionManager subscriptionManager, AppConfig config, AuthProvider authProvider,
            OfflineMessageStore offlineMessageStore) {
        this(vertx, sessionManager, subscriptionManager, config, authProvider, new NoOpAclProvider(), null, offlineMessageStore);
    }

    public ConnectHandler(Vertx vertx, SessionManager sessionManager,
            SubscriptionManager subscriptionManager, AppConfig config,
            AuthProvider authProvider, AclProvider aclProvider,
            OutboundMessageDelivery outboundDelivery) {
        this(vertx, sessionManager, subscriptionManager, config, authProvider, aclProvider, outboundDelivery, null);
    }

    public ConnectHandler(Vertx vertx, SessionManager sessionManager,
            SubscriptionManager subscriptionManager, AppConfig config,
            AuthProvider authProvider, AclProvider aclProvider,
            OutboundMessageDelivery outboundDelivery,
            OfflineMessageStore offlineMessageStore) {
        this.vertx = vertx;
        this.sessionManager = sessionManager;
        this.subscriptionManager = subscriptionManager;
        this.config = config;
        this.authProvider = authProvider;
        this.aclProvider = aclProvider != null ? aclProvider : new NoOpAclProvider();
        this.outboundDelivery = outboundDelivery != null
                ? outboundDelivery
                : new OutboundMessageDelivery(sessionManager, config);
        this.offlineMessageStore = offlineMessageStore;
    }

    /**
     * Handle a new MQTT connection
     * 
     * @param endpoint      The MQTT endpoint
     * @param localSessions Local session storage
     * @return Future containing the client session
     */
    public Future<ClientSession> handle(MqttEndpoint endpoint,
            ConcurrentHashMap<String, ClientSession> localSessions) {
        return handle(endpoint, localSessions, null);
    }

    /**
     * Handle a new MQTT connection
     * 
     * @param endpoint      The MQTT endpoint
     * @param localSessions Local session storage
     * @param verticleId    Unique identifier of the owning verticle instance
     * @return Future containing the client session
     */
    public Future<ClientSession> handle(MqttEndpoint endpoint,
            ConcurrentHashMap<String, ClientSession> localSessions,
            String verticleId) {
        String clientId = endpoint.clientIdentifier();
        boolean cleanSession = endpoint.isCleanSession();

        // Extract auth info
        String username = endpoint.auth() != null ? endpoint.auth().getUsername() : null;
        String password = endpoint.auth() != null ? endpoint.auth().getPassword() : null;

        log.debug("CONNECT: clientId={}, cleanSession={}, username={}",
                clientId, cleanSession, username);

        // Validate keep-alive against configured maximum (keepAlive=0 disables keep-alive per MQTT 3.1.1 Section 3.1.2.10)
        int keepAliveSeconds = endpoint.keepAliveTimeSeconds();
        int keepAliveMax = config.getKeepAliveMax();
        if (keepAliveSeconds < 0
                || (keepAliveMax > 0 && keepAliveSeconds > keepAliveMax)) {
            log.warn("Invalid keep-alive {}s for client {} (max allowed: {}s)",
                    keepAliveSeconds, clientId, keepAliveMax);
            try {
                endpoint.reject(MqttConnectReturnCode.CONNECTION_REFUSED_SERVER_UNAVAILABLE);
            } catch (IllegalStateException e) {
                log.debug("Endpoint already closed for {}", clientId);
            }
            return Future.failedFuture(
                    "Invalid keep-alive: " + keepAliveSeconds + "s (max allowed: " + keepAliveMax + "s)");
        }

        // Validate client ID per MQTT 3.1.1 [MQTT-3.1.3-7] and [MQTT-3.1.3-8]
        if (clientId == null || clientId.isEmpty()) {
            if (!cleanSession) {
                log.warn("Rejecting CONNECT with empty clientId and cleanSession=false ([MQTT-3.1.3-8])");
                try {
                    endpoint.reject(MqttConnectReturnCode.CONNECTION_REFUSED_IDENTIFIER_REJECTED);
                } catch (IllegalStateException e) {
                    log.debug("Endpoint already closed for empty clientId");
                }
                return Future.failedFuture("Empty clientId is not allowed when cleanSession=false");
            }
            clientId = generateClientId();
            log.debug("Generated client ID: {}", clientId);
        }

        final String finalClientId = clientId;

        // Validate Will topic per MQTT 3.1.1 Sections 3.1.2.5 and 4.7 before ACL checks
        if (endpoint.will() != null && endpoint.will().isWillFlag()) {
            String willTopic = endpoint.will().getWillTopic();
            if (!PublishHandler.isValidPublishTopic(willTopic)) {
                log.warn("Rejecting CONNECT for client={}: invalid Will topic '{}'", finalClientId, willTopic);
                try {
                    endpoint.reject(MqttConnectReturnCode.CONNECTION_REFUSED_NOT_AUTHORIZED);
                } catch (IllegalStateException e) {
                    log.debug("Endpoint already closed for {}", finalClientId);
                }
                return Future.failedFuture("Invalid Will topic");
            }
        }

        // Authenticate first
        return authProvider.authenticate(finalClientId, username, password)
                .compose(authResult -> {
                    if (!authResult.isSuccess()) {
                        log.warn("Authentication failed for {}: {}", finalClientId, authResult.getErrorMessage());
                        endpoint.reject(MqttConnectReturnCode.CONNECTION_REFUSED_BAD_USER_NAME_OR_PASSWORD);
                        return Future.failedFuture("Authentication failed: " + authResult.getErrorMessage());
                    }

                    String effectiveUsername = username != null ? username : authResult.getPrincipal();
                    log.debug("Authentication successful for {} as {}", finalClientId, effectiveUsername);

                    // Enforce ACTION_CONNECT ACL check before session creation
                    return aclProvider.checkPermission(finalClientId, effectiveUsername,
                                    AclProvider.ACTION_CONNECT, null)
                            .compose(connectAllowed -> {
                                if (!Boolean.TRUE.equals(connectAllowed)) {
                                    log.warn("ACL denied CONNECT for client={} user={}",
                                            finalClientId, effectiveUsername);
                                    endpoint.reject(MqttConnectReturnCode.CONNECTION_REFUSED_NOT_AUTHORIZED);
                                    return Future.failedFuture("Not authorized to connect: " + finalClientId);
                                }

                                // If CONNECT declares a Will message, enforce ACTION_PUBLISH on the Will topic
                                if (endpoint.will() != null && endpoint.will().isWillFlag()) {
                                    String willTopic = endpoint.will().getWillTopic();
                                    return aclProvider.checkPermission(finalClientId, effectiveUsername,
                                                    AclProvider.ACTION_PUBLISH, willTopic)
                                            .compose(willAllowed -> {
                                                if (!Boolean.TRUE.equals(willAllowed)) {
                                                    log.warn("ACL denied Will PUBLISH for client={} user={} topic={}",
                                                            finalClientId, effectiveUsername, willTopic);
                                                    endpoint.reject(
                                                            MqttConnectReturnCode.CONNECTION_REFUSED_NOT_AUTHORIZED);
                                                    return Future.failedFuture(
                                                            "Not authorized to publish Will topic: " + willTopic);
                                                }
                                                return proceedToSession(endpoint, finalClientId, cleanSession,
                                                        effectiveUsername, localSessions, verticleId);
                                            });
                                }

                                return proceedToSession(endpoint, finalClientId, cleanSession,
                                        effectiveUsername, localSessions, verticleId);
                            });
                });
    }

    private boolean isOwnershipEnforced() {
        return config.isAuthEnabled() && !(authProvider instanceof NoOpAuthProvider);
    }

    private Future<ClientSession> proceedToSession(MqttEndpoint endpoint, String finalClientId,
            boolean cleanSession, String effectiveUsername,
            ConcurrentHashMap<String, ClientSession> localSessions,
            String verticleId) {
        boolean enforceOwnership = isOwnershipEnforced();
        if (enforceOwnership && (effectiveUsername == null || effectiveUsername.isBlank())) {
            log.warn("Rejecting CONNECT for clientId={}: missing authenticated username", finalClientId);
            rejectSafely(endpoint, finalClientId, MqttConnectReturnCode.CONNECTION_REFUSED_NOT_AUTHORIZED);
            return Future.failedFuture(new SessionOwnershipException(
                    finalClientId, effectiveUsername,
                    "Authenticated username is required for clientId=" + finalClientId));
        }

        // Check for existing connection
        return sessionManager.isClientConnected(finalClientId)
                .compose(isConnected -> {
                    if (isConnected) {
                        if (enforceOwnership) {
                            return sessionManager.isSessionOwnedBy(finalClientId, effectiveUsername)
                                    .compose(owned -> {
                                        if (!Boolean.TRUE.equals(owned)) {
                                            log.warn("Ownership check rejected CONNECT for active clientId={} requestingUser={}",
                                                    finalClientId, effectiveUsername);
                                            rejectSafely(endpoint, finalClientId,
                                                    MqttConnectReturnCode.CONNECTION_REFUSED_NOT_AUTHORIZED);
                                            return Future.failedFuture(new SessionOwnershipException(
                                                    finalClientId, effectiveUsername,
                                                    "Active session for clientId=" + finalClientId + " is owned by another user"));
                                        }
                                        log.info("Client {} already connected by same owner, disconnecting existing", finalClientId);
                                        return sessionManager.forceDisconnect(finalClientId)
                                                .compose(v -> createSession(endpoint, finalClientId, cleanSession,
                                                        effectiveUsername, enforceOwnership, localSessions, verticleId));
                                    });
                        }
                        log.info("Client {} already connected, disconnecting existing", finalClientId);
                        return sessionManager.forceDisconnect(finalClientId)
                                .compose(v -> createSession(endpoint, finalClientId, cleanSession,
                                        effectiveUsername, false, localSessions, verticleId));
                    } else {
                        return createSession(endpoint, finalClientId, cleanSession,
                                effectiveUsername, enforceOwnership, localSessions, verticleId);
                    }
                });
    }

    private Future<ClientSession> createSession(MqttEndpoint endpoint, String clientId,
            boolean cleanSession, String username, boolean enforceOwnership,
            ConcurrentHashMap<String, ClientSession> localSessions,
            String verticleId) {
        return sessionManager.createSession(clientId, cleanSession, username, enforceOwnership)
                .compose(session -> {
                    // Clear any stale subscriptions from a prior connection before accepting a clean session
                    if (cleanSession) {
                        subscriptionManager.removeAllSubscriptions(clientId);
                    }

                    // Update session with connection details, owning verticle, and event loop context
                    session.setEndpoint(endpoint);
                    session.setContext(vertx.getOrCreateContext());
                    session.setVerticleId(verticleId);
                    session.setNodeId(config.getNodeName());
                    session.setConnectedAt(Instant.now());
                    session.touch();
                    session.setKeepAliveSeconds(endpoint.keepAliveTimeSeconds());
                    if (username != null) {
                        session.setUsername(username);
                    }

                    // Handle Will message (explicitly clear if absent so restored sessions don't retain stale LWT)
                    if (endpoint.will() != null && endpoint.will().isWillFlag()) {
                        session.setWillMessage(ClientSession.WillMessage.builder()
                                .topic(endpoint.will().getWillTopic())
                                .payload(endpoint.will().getWillMessageBytes())
                                .qos(endpoint.will().getWillQos())
                                .retain(endpoint.will().isWillRetain())
                                .build());
                    } else {
                        session.setWillMessage(null);
                    }

                    boolean sessionPresent = !cleanSession && (session.isRestored() || session.hasPersistentState());

                    if (cleanSession) {
                        localSessions.put(clientId, session);
                        endpoint.accept(false);

                        log.info("Client connected: {} (sessionPresent: false, connectionId: {})",
                                clientId, session.getConnectionId());

                        subscriptionManager.removeAllSubscriptions(clientId);
                        if (offlineMessageStore != null) {
                            offlineMessageStore.clear(clientId);
                        }

                        sessionManager.updateSession(session)
                                .onFailure(err -> log.warn("Failed to update session in store for {}: {}", clientId,
                                        err.getMessage()));

                        return Future.succeededFuture(session);
                    }

                    // Re-validate restored topic subscriptions against ACL before registering or replaying messages
                    return revalidateRestoredSubscriptions(clientId, session)
                            .map(allowedSubscriptions -> {
                                localSessions.put(clientId, session);
                                endpoint.accept(sessionPresent);

                                log.info("Client connected: {} (sessionPresent: {}, connectionId: {})",
                                        clientId, sessionPresent, session.getConnectionId());

                                // Remove client from local/cluster offline subscription trie on reconnect
                                subscriptionManager.markClientOnline(clientId);

                                if (!allowedSubscriptions.isEmpty()) {
                                    allowedSubscriptions.forEach(
                                            (topic, qos) -> subscriptionManager.addSubscription(clientId, topic, qos));
                                }

                                // Replay pending outbound QoS 1/2 packets BEFORE draining offline messages
                                // so freshly drained offline packets are not replayed a second time.
                                boolean shouldReplay = sessionPresent && outboundDelivery != null;
                                boolean shouldDrainOffline = offlineMessageStore != null;
                                if (shouldReplay || shouldDrainOffline) {
                                    vertx.runOnContext(v -> {
                                        if (!session.isConnected() || session.getEndpoint() != endpoint) {
                                            return;
                                        }
                                        if (shouldReplay) {
                                            outboundDelivery.replaySession(session);
                                        }
                                        if (shouldDrainOffline) {
                                            drainOfflineMessages(endpoint, session);
                                        }
                                    });
                                }

                                // Update session in background - don't fail the connection if this fails
                                sessionManager.updateSession(session)
                                        .onFailure(err -> log.warn("Failed to update session in store for {}: {}",
                                                clientId, err.getMessage()));

                                return session;
                            });
                })
                .recover(err -> {
                    if (isOwnershipViolation(err)) {
                        log.warn("Ownership check rejected CONNECT for clientId={} requestingUser={}: {}",
                                clientId, username, err.getMessage());
                        rejectSafely(endpoint, clientId, MqttConnectReturnCode.CONNECTION_REFUSED_NOT_AUTHORIZED);
                    } else {
                        log.error("Failed to create session for {}: {}", clientId, err.getMessage());
                        rejectSafely(endpoint, clientId, MqttConnectReturnCode.CONNECTION_REFUSED_SERVER_UNAVAILABLE);
                    }
                    return Future.failedFuture(err);
                });
    }

    private Future<Map<String, Integer>> revalidateRestoredSubscriptions(String clientId, ClientSession session) {
        Map<String, Integer> currentSubscriptions = session.getSubscriptions();
        if (currentSubscriptions == null || currentSubscriptions.isEmpty()) {
            return Future.succeededFuture(Map.of());
        }

        List<Map.Entry<String, Integer>> snapshot = new ArrayList<>(currentSubscriptions.entrySet());
        String effectiveUser = session.getUsername();
        List<Future<Boolean>> checks = new ArrayList<>(snapshot.size());
        for (Map.Entry<String, Integer> entry : snapshot) {
            String topic = entry.getKey();
            Future<Boolean> check = aclProvider
                    .checkPermission(clientId, effectiveUser, AclProvider.ACTION_SUBSCRIBE, topic)
                    .recover(err -> {
                        log.warn("ACL check failed while restoring subscription for clientId={} user={} topic={}: {}",
                                clientId, effectiveUser, topic, err.getMessage());
                        return Future.succeededFuture(false);
                    });
            checks.add(check);
        }

        return Future.all(checks).map(cf -> {
            Map<String, Integer> allowed = new LinkedHashMap<>();
            for (int i = 0; i < snapshot.size(); i++) {
                Map.Entry<String, Integer> entry = snapshot.get(i);
                String topic = entry.getKey();
                Integer qos = entry.getValue();
                if (Boolean.TRUE.equals(checks.get(i).result())) {
                    allowed.put(topic, qos);
                } else {
                    log.warn("ACL revoked restored subscription for clientId={} user={} topic={}",
                            clientId, effectiveUser, topic);
                    session.removeSubscription(topic);
                    subscriptionManager.removeSubscription(clientId, topic);
                }
            }
            return allowed;
        });
    }

    private static boolean isOwnershipViolation(Throwable err) {
        Throwable cursor = err;
        while (cursor != null) {
            if (cursor instanceof SessionOwnershipException) {
                return true;
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    private void rejectSafely(MqttEndpoint endpoint, String clientId, MqttConnectReturnCode returnCode) {
        try {
            endpoint.reject(returnCode);
        } catch (IllegalStateException e) {
            log.debug("Endpoint already closed for {}", clientId);
        }
    }

    private void drainOfflineMessages(MqttEndpoint endpoint, ClientSession session) {
        if (!session.isConnected() || session.getEndpoint() != endpoint) {
            return;
        }
        String clientId = session.getClientId();
        offlineMessageStore.drain(clientId)
                .onSuccess(messages -> {
                    if (messages == null || messages.isEmpty()) {
                        return;
                    }
                    log.info("Draining {} offline messages for reconnected client {}", messages.size(), clientId);
                    for (OfflineMessage msg : messages) {
                        if (!session.isConnected() || session.getEndpoint() != endpoint) {
                            log.debug("Endpoint closed while draining offline messages for {}", clientId);
                            break;
                        }
                        // MQTT 3.1.1 Section 3.3.1.3 [MQTT-3.3.1-9]: offline subscription deliveries must have retain=false
                        outboundDelivery.deliver(
                                session,
                                msg.getTopic(),
                                msg.getPayloadAsBuffer(),
                                msg.getQos(),
                                false);
                    }
                })
                .onFailure(err -> log.warn("Failed to drain offline messages for {}: {}", clientId, err.getMessage()));
    }

    private String generateClientId() {
        return "dynamq-" + java.util.UUID.randomUUID().toString().substring(0, 8);
    }
}
