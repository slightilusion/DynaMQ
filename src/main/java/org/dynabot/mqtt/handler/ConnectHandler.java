package org.dynabot.mqtt.handler;

import io.netty.handler.codec.mqtt.MqttConnectReturnCode;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.mqtt.MqttEndpoint;
import lombok.extern.slf4j.Slf4j;
import org.dynabot.acl.AclProvider;
import org.dynabot.acl.NoOpAclProvider;
import org.dynabot.auth.AuthProvider;
import org.dynabot.config.AppConfig;
import org.dynabot.mqtt.delivery.OutboundMessageDelivery;
import org.dynabot.session.ClientSession;
import org.dynabot.session.SessionManager;
import org.dynabot.subscription.SubscriptionManager;

import java.time.Instant;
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

    public ConnectHandler(Vertx vertx, SessionManager sessionManager,
            SubscriptionManager subscriptionManager, AppConfig config, AuthProvider authProvider) {
        this(vertx, sessionManager, subscriptionManager, config, authProvider, new NoOpAclProvider(), null);
    }

    public ConnectHandler(Vertx vertx, SessionManager sessionManager,
            SubscriptionManager subscriptionManager, AppConfig config,
            AuthProvider authProvider, AclProvider aclProvider) {
        this(vertx, sessionManager, subscriptionManager, config, authProvider, aclProvider, null);
    }

    public ConnectHandler(Vertx vertx, SessionManager sessionManager,
            SubscriptionManager subscriptionManager, AppConfig config, AuthProvider authProvider,
            OutboundMessageDelivery outboundDelivery) {
        this(vertx, sessionManager, subscriptionManager, config, authProvider, new NoOpAclProvider(), outboundDelivery);
    }

    public ConnectHandler(Vertx vertx, SessionManager sessionManager,
            SubscriptionManager subscriptionManager, AppConfig config,
            AuthProvider authProvider, AclProvider aclProvider,
            OutboundMessageDelivery outboundDelivery) {
        this.vertx = vertx;
        this.sessionManager = sessionManager;
        this.subscriptionManager = subscriptionManager;
        this.config = config;
        this.authProvider = authProvider;
        this.aclProvider = aclProvider != null ? aclProvider : new NoOpAclProvider();
        this.outboundDelivery = outboundDelivery;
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

        // Validate keep-alive against configured maximum
        int keepAliveSeconds = endpoint.keepAliveTimeSeconds();
        int keepAliveMax = config.getKeepAliveMax();
        if (keepAliveSeconds < 0
                || (keepAliveMax > 0 && (keepAliveSeconds == 0 || keepAliveSeconds > keepAliveMax))) {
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

        // Validate client ID
        if (clientId == null || clientId.isEmpty()) {
            clientId = generateClientId();
            log.debug("Generated client ID: {}", clientId);
        }

        final String finalClientId = clientId;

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
                                    if (willTopic == null || willTopic.isEmpty()) {
                                        log.warn("ACL denied CONNECT for client={}: empty Will topic", finalClientId);
                                        endpoint.reject(MqttConnectReturnCode.CONNECTION_REFUSED_NOT_AUTHORIZED);
                                        return Future.failedFuture("Invalid Will topic");
                                    }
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

    private Future<ClientSession> proceedToSession(MqttEndpoint endpoint, String finalClientId,
            boolean cleanSession, String effectiveUsername,
            ConcurrentHashMap<String, ClientSession> localSessions,
            String verticleId) {
        // Check for existing connection
        return sessionManager.isClientConnected(finalClientId)
                .compose(isConnected -> {
                    if (isConnected) {
                        log.info("Client {} already connected, disconnecting existing", finalClientId);
                        return sessionManager.forceDisconnect(finalClientId)
                                .compose(v -> createSession(endpoint, finalClientId, cleanSession,
                                        effectiveUsername, localSessions, verticleId));
                    } else {
                        return createSession(endpoint, finalClientId, cleanSession,
                                effectiveUsername, localSessions, verticleId);
                    }
                });
    }

    private Future<ClientSession> createSession(MqttEndpoint endpoint, String clientId,
            boolean cleanSession, String username,
            ConcurrentHashMap<String, ClientSession> localSessions,
            String verticleId) {
        return sessionManager.createSession(clientId, cleanSession)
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
                    session.setKeepAliveSeconds(endpoint.keepAliveTimeSeconds());
                    session.setUsername(username);

                    if (endpoint.auth() != null) {
                        session.setUsername(endpoint.auth().getUsername());
                    }

                    // Handle Will message
                    if (endpoint.will() != null && endpoint.will().isWillFlag()) {
                        session.setWillMessage(ClientSession.WillMessage.builder()
                                .topic(endpoint.will().getWillTopic())
                                .payload(endpoint.will().getWillMessageBytes())
                                .qos(endpoint.will().getWillQos())
                                .retain(endpoint.will().isWillRetain())
                                .build());
                    }

                    // Store in local sessions
                    localSessions.put(clientId, session);

                    // Accept connection BEFORE updateSession (in case updateSession is slow/fails)
                    boolean sessionPresent = !cleanSession && (session.isRestored() || session.hasPersistentState());
                    endpoint.accept(sessionPresent);

                    log.info("Client connected: {} (sessionPresent: {})", clientId, sessionPresent);

                    // If session was restored, re-register subscriptions and replay pending outbound packets
                    if (sessionPresent) {
                        session.getSubscriptions()
                                .forEach((topic, qos) -> subscriptionManager.addSubscription(clientId, topic, qos));

                        if (outboundDelivery != null) {
                            vertx.runOnContext(v -> outboundDelivery.replaySession(session));
                        }
                    }

                    // Update session in background - don't fail the connection if this fails
                    sessionManager.updateSession(session)
                            .onFailure(err -> log.warn("Failed to update session in store for {}: {}", clientId,
                                    err.getMessage()));

                    return Future.succeededFuture(session);
                })
                .recover(err -> {
                    log.error("Failed to create session for {}: {}", clientId, err.getMessage());
                    try {
                        endpoint.reject(MqttConnectReturnCode.CONNECTION_REFUSED_SERVER_UNAVAILABLE);
                    } catch (IllegalStateException e) {
                        // Endpoint already closed, ignore
                        log.debug("Endpoint already closed for {}", clientId);
                    }
                    return Future.failedFuture(err);
                });
    }

    private String generateClientId() {
        return "dynamq-" + java.util.UUID.randomUUID().toString().substring(0, 8);
    }
}
