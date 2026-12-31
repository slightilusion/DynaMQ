package org.dynabot.mqtt;

import io.netty.handler.codec.mqtt.MqttConnectReturnCode;
import io.vertx.core.AbstractVerticle;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.mqtt.MqttEndpoint;
import io.vertx.mqtt.MqttServer;
import io.vertx.mqtt.MqttServerOptions;
import io.vertx.mqtt.messages.MqttPublishMessage;
import io.vertx.mqtt.messages.MqttSubscribeMessage;
import io.vertx.mqtt.messages.MqttUnsubscribeMessage;
import lombok.extern.slf4j.Slf4j;
import org.dynabot.acl.AclProvider;
import org.dynabot.acl.RedisAclProvider;
import org.dynabot.auth.AuthProvider;
import org.dynabot.cluster.ClusterMessageRouter;
import org.dynabot.config.AppConfig;
import org.dynabot.mqtt.delivery.OutboundMessageDelivery;
import org.dynabot.mqtt.handler.ConnectHandler;
import org.dynabot.mqtt.handler.DisconnectHandler;
import org.dynabot.mqtt.handler.PublishHandler;
import org.dynabot.mqtt.handler.SubscribeHandler;
import org.dynabot.mqtt.retry.MessageRetryScheduler;
import org.dynabot.retain.RedisRetainMessageStore;
import org.dynabot.retain.RetainMessageStore;
import org.dynabot.routing.RouteManager;
import org.dynabot.session.ClientSession;
import org.dynabot.session.OfflineMessageStore;
import org.dynabot.session.RedisSessionManager;
import org.dynabot.session.ResilientRedisClient;
import org.dynabot.session.SessionManager;
import org.dynabot.subscription.SubscriptionManager;
import org.slf4j.MDC;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Core MQTT Broker Verticle.
 * Handles MQTT client connections and message routing.
 * Multiple instances are deployed to utilize all CPU cores.
 */
@Slf4j
public class MqttBrokerVerticle extends AbstractVerticle {

    private MqttServer mqttServer;
    private MqttServer sslServer;
    private MqttServer wsServer;
    private MqttServer wssServer;
    private final List<MqttServer> startedServers = new ArrayList<>();
    private AppConfig appConfig;
    private ReloadableTlsManager tlsManager;
    private boolean tlsListenerRegistered;

    // Unique identifier per verticle instance (deploymentID() is shared across instances)
    private final String verticleId = UUID.randomUUID().toString();
    private final boolean ownsSharedManagers;
    private final boolean ownsRetainStore;

    // Local session storage (connections owned by this verticle instance)
    private final ConcurrentHashMap<String, ClientSession> localSessions = new ConcurrentHashMap<>();

    // Active rate-limiter slot release callbacks (for cleanup on verticle stop)
    private final Set<Runnable> activeReleaseCallbacks = ConcurrentHashMap.newKeySet();

    // Handlers
    private ConnectHandler connectHandler;
    private PublishHandler publishHandler;
    private SubscribeHandler subscribeHandler;
    private DisconnectHandler disconnectHandler;

    // Shared managers (injected once per node by DynaMQApplication)
    private SessionManager sessionManager;
    private SubscriptionManager subscriptionManager;
    private RetainMessageStore retainMessageStore;
    private OutboundMessageDelivery outboundDelivery;
    private OfflineMessageStore offlineMessageStore;
    private MessageRetryScheduler retryScheduler;
    private AuthProvider authProvider;
    private ClusterMessageRouter clusterRouter;
    private AclProvider aclProvider;
    private RouteManager routeManager;
    private ConnectionRateLimiter rateLimiter;

    // Metrics
    private final AtomicLong activeConnections = new AtomicLong(0);
    private final AtomicLong totalMessagesReceived = new AtomicLong(0);
    private final AtomicLong totalMessagesSent = new AtomicLong(0);
    private Long idleSweepTimerId;

    // Graceful shutdown / draining state
    private static final long DRAIN_POLL_INTERVAL_MS = 50L;
    private final AtomicBoolean draining = new AtomicBoolean(false);
    private final AtomicBoolean closingEndpoints = new AtomicBoolean(false);
    private final AtomicInteger pendingPersistOps = new AtomicInteger(0);
    private volatile Runnable drainCheckCallback;

    public MqttBrokerVerticle() {
        this(null, null, null, null);
    }

    public MqttBrokerVerticle(SessionManager sessionManager, SubscriptionManager subscriptionManager,
            ClusterMessageRouter clusterRouter) {
        this(sessionManager, subscriptionManager, clusterRouter, null);
    }

    public MqttBrokerVerticle(SessionManager sessionManager, SubscriptionManager subscriptionManager,
            ClusterMessageRouter clusterRouter, RetainMessageStore retainMessageStore) {
        this.sessionManager = sessionManager;
        this.subscriptionManager = subscriptionManager;
        this.clusterRouter = clusterRouter;
        this.retainMessageStore = retainMessageStore;
        this.ownsSharedManagers = (sessionManager == null && subscriptionManager == null && clusterRouter == null);
        this.ownsRetainStore = (retainMessageStore == null);
    }

    @Override
    public void start(Promise<Void> startPromise) {
        // Load configuration
        appConfig = new AppConfig(config());
        MDC.put("nodeId", appConfig.getNodeName());

        log.info("Starting MqttBrokerVerticle ({}) on thread: {}", verticleId, Thread.currentThread().getName());

        // Initialize managers
        initializeManagers();

        // Initialize handlers
        initializeHandlers();

        // Start MQTT servers
        startMqttServers(startPromise);

        // Enforce configured idleTimeoutSeconds on connected sessions
        startIdleSweepTimer();
    }

    private void startIdleSweepTimer() {
        int idleTimeoutSeconds = appConfig.getIdleTimeoutSeconds();
        this.idleSweepTimerId = vertx.setPeriodic(1000L, id -> sweepIdleSessions(idleTimeoutSeconds));
    }

    void sweepIdleSessions(int idleTimeoutSeconds) {
        java.time.Instant now = java.time.Instant.now();
        localSessions.values().forEach(session -> {
            int keepAliveSeconds = session.getKeepAliveSeconds();
            long timeoutMs;
            if (keepAliveSeconds > 0) {
                timeoutMs = keepAliveSeconds * 1500L;
            } else if (idleTimeoutSeconds > 0) {
                timeoutMs = idleTimeoutSeconds * 1000L;
            } else {
                return;
            }
            java.time.Instant lastActivity = session.getLastActivityAt();
            java.time.Instant cutoff = now.minusMillis(timeoutMs);
            MqttEndpoint ep = session.getEndpoint();
            if (lastActivity != null && lastActivity.isBefore(cutoff) && ep != null && ep.isConnected()) {
                log.warn("Closing idle MQTT connection for client {} (keepAlive={}s, timeoutMs={}, lastActivity={})",
                        session.getClientId(), keepAliveSeconds, timeoutMs, lastActivity);
                ep.close();
            }
        });
    }

    private void startMqttServers(Promise<Void> startPromise) {
        if (!appConfig.isPlaintextEnabled()
                && !appConfig.isSslEnabled()
                && !appConfig.isWebsocketEnabled()
                && !appConfig.isWssEnabled()) {
            IllegalStateException err = new IllegalStateException(
                    "All MQTT listeners (plaintext TCP, TLS, WebSocket, WSS) are disabled. Enable at least one listener.");
            log.error(err.getMessage());
            startPromise.fail(err);
            return;
        }

        io.vertx.core.Future<Void> chain = io.vertx.core.Future.succeededFuture();

        if (appConfig.isPlaintextEnabled()) {
            chain = chain.compose(v -> startPlaintextServer());
        } else {
            log.info("Plaintext MQTT TCP listener (port {}) is disabled", appConfig.getServerPort());
        }

        boolean needsTls = appConfig.isSslEnabled() || appConfig.isWssEnabled();
        if (needsTls) {
            tlsManager = ReloadableTlsManager.getShared(vertx, appConfig);
            tlsManager.registerListener();
            tlsListenerRegistered = true;
            chain = chain.compose(v -> tlsManager.ensureInitialized().mapEmpty());
        }

        if (appConfig.isSslEnabled()) {
            chain = chain.compose(v -> startSslServer());
        }

        if (appConfig.isWebsocketEnabled()) {
            chain = chain.compose(v -> startWebSocketServer());
        }

        if (appConfig.isWssEnabled()) {
            chain = chain.compose(v -> startWssServer());
        }

        chain.onSuccess(v -> {
                    if (tlsManager != null) {
                        tlsManager.startPolling();
                    }
                    startPromise.complete();
                })
                .onFailure(err -> {
                    log.error("Failed to start MQTT Server", err);
                    if (tlsListenerRegistered && tlsManager != null) {
                        tlsManager.unregisterListener();
                        tlsListenerRegistered = false;
                    }
                    closeStartedServers();
                    startPromise.fail(err);
                });
    }

    private MqttServerOptions createBaseServerOptions(int port) {
        MqttServerOptions options = new MqttServerOptions();
        options.setPort(port);
        options.setMaxMessageSize(appConfig.getMaxMessageSize());
        options.setMaxClientIdLength(appConfig.getMaxClientIdLength());
        options.setReusePort(appConfig.isReusePort());
        // Note: In Vert.x 4.5.11, NetServerImpl adds an IdleStateHandler named "idle" when
        // NetServerOptions.idleTimeout > 0, and MqttServerImpl.initChannel() unconditionally
        // adds another IdleStateHandler also named "idle" for timeoutOnConnect, causing
        // IllegalArgumentException: Duplicate handler name: idle on every connection.
        // We therefore configure timeoutOnConnect here and enforce idleTimeoutSeconds on
        // connected sessions via MqttBrokerVerticle's periodic idle sweep.
        int connectTimeout = appConfig.getIdleTimeoutSeconds() > 0
                ? Math.min(10, appConfig.getIdleTimeoutSeconds())
                : 10;
        options.setTimeoutOnConnect(connectTimeout);
        return options;
    }

    MqttServerOptions buildPlaintextServerOptions() {
        MqttServerOptions options = createBaseServerOptions(appConfig.getServerPort());
        options.setUseProxyProtocol(appConfig.isProxyProtocolEnabled());
        return options;
    }

    MqttServerOptions buildWebSocketServerOptions() {
        MqttServerOptions options = createBaseServerOptions(appConfig.getWebsocketPort());
        options.setUseWebSocket(true);
        return options;
    }

    MqttServerOptions buildWssServerOptions() {
        MqttServerOptions wssOptions = createBaseServerOptions(appConfig.getWssPort());
        wssOptions.setUseWebSocket(true);
        if (tlsManager != null && tlsManager.isInitialized()) {
            tlsManager.configureServerOptions(wssOptions);
        } else {
            SslConfigHelper.configureTls(wssOptions, appConfig);
        }
        return wssOptions;
    }

    MqttServerOptions buildSslServerOptions() {
        MqttServerOptions sslOptions = createBaseServerOptions(appConfig.getSslPort());
        sslOptions.setUseProxyProtocol(appConfig.isProxyProtocolEnabled());
        if (tlsManager != null && tlsManager.isInitialized()) {
            tlsManager.configureServerOptions(sslOptions);
        } else {
            SslConfigHelper.configureTls(sslOptions, appConfig);
        }
        return sslOptions;
    }

    private io.vertx.core.Future<Void> startPlaintextServer() {
        MqttServerOptions options = buildPlaintextServerOptions();

        mqttServer = MqttServer.create(vertx, options);
        mqttServer.endpointHandler(this::handleEndpoint);

        return mqttServer.listen()
                .map(server -> {
                    startedServers.add(server);
                    log.info("MQTT Server started on port {} (verticle: {})",
                            server.actualPort(), deploymentID());
                    return (Void) null;
                });
    }

    private io.vertx.core.Future<Void> startWebSocketServer() {
        try {
            MqttServerOptions wsOptions = buildWebSocketServerOptions();

            this.wsServer = MqttServer.create(vertx, wsOptions);
            this.wsServer.endpointHandler(this::handleEndpoint);

            return this.wsServer.listen()
                    .map(server -> {
                        startedServers.add(server);
                        log.info("MQTT WebSocket Server started on port {} (verticle: {})",
                                server.actualPort(), deploymentID());
                        return (Void) null;
                    });
        } catch (Exception e) {
            log.error("Failed to configure WebSocket server", e);
            return io.vertx.core.Future.failedFuture(e);
        }
    }

    private io.vertx.core.Future<Void> startWssServer() {
        try {
            MqttServerOptions wssOptions = buildWssServerOptions();

            this.wssServer = MqttServer.create(vertx, wssOptions);
            this.wssServer.endpointHandler(this::handleEndpoint);

            return this.wssServer.listen()
                    .map(server -> {
                        startedServers.add(server);
                        log.info("MQTT WSS Server started on port {} (verticle: {})",
                                server.actualPort(), deploymentID());
                        return (Void) null;
                    });
        } catch (Exception e) {
            log.error("Failed to configure WSS server", e);
            return io.vertx.core.Future.failedFuture(e);
        }
    }

    private io.vertx.core.Future<Void> startSslServer() {
        try {
            MqttServerOptions sslOptions = buildSslServerOptions();

            this.sslServer = MqttServer.create(vertx, sslOptions);
            this.sslServer.endpointHandler(this::handleEndpoint);

            return this.sslServer.listen()
                    .map(server -> {
                        startedServers.add(server);
                        log.info("MQTT SSL Server started on port {} (verticle: {})",
                                server.actualPort(), deploymentID());
                        return (Void) null;
                    });
        } catch (Exception e) {
            log.error("Failed to configure SSL server", e);
            return io.vertx.core.Future.failedFuture(e);
        }
    }

    private io.vertx.core.Future<Void> closeStartedServers() {
        if (startedServers.isEmpty()) {
            return io.vertx.core.Future.succeededFuture();
        }
        List<io.vertx.core.Future<Void>> closeFutures = new ArrayList<>();
        for (MqttServer server : startedServers) {
            closeFutures.add(server.close());
        }
        startedServers.clear();
        return io.vertx.core.Future.join(closeFutures).mapEmpty();
    }

    @Override
    public void stop(Promise<Void> stopPromise) {
        log.info("Stopping MqttBrokerVerticle: {}", deploymentID());
        draining.set(true);
        if (outboundDelivery != null) {
            outboundDelivery.setDraining(true);
        }

        // Stop idle sweep timer, but keep retryScheduler and sessionManager active during QoS drain
        if (idleSweepTimerId != null) {
            vertx.cancelTimer(idleSweepTimerId);
            idleSweepTimerId = null;
        }

        // Phase 1: Close all listeners (TCP, SSL, WebSocket, WSS) first so no new connections arrive
        closeAllListeners()
                // Phase 2: Wait for inflight QoS 1/2 handshakes (and state persistence) to drain or timeout
                .compose(v -> awaitQoSDrain())
                // Phase 3: Stop retry scheduler, close remaining endpoints cleanly, flush Kafka, stop managers
                .compose(v -> finishStop())
                .onComplete(ar -> {
                    if (ar.failed()) {
                        log.warn("Some resources encountered errors during MqttBrokerVerticle stop: {}",
                                ar.cause().getMessage());
                    }
                    stopPromise.complete();
                });
    }

    private Future<Void> closeAllListeners() {
        List<Future<?>> listenerCloseFutures = new ArrayList<>();
        Set<MqttServer> serversToClose = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        serversToClose.addAll(startedServers);
        startedServers.clear();
        if (mqttServer != null) {
            serversToClose.add(mqttServer);
        }
        if (sslServer != null) {
            serversToClose.add(sslServer);
        }
        if (wsServer != null) {
            serversToClose.add(wsServer);
        }
        if (wssServer != null) {
            serversToClose.add(wssServer);
        }
        if (tlsListenerRegistered && tlsManager != null) {
            tlsManager.unregisterListener();
            tlsListenerRegistered = false;
        }
        for (MqttServer server : serversToClose) {
            listenerCloseFutures.add(server.close()
                    .onComplete(ar -> log.info("MQTT Server stopped for verticle: {}", deploymentID()))
                    .recover(err -> {
                        log.warn("Error closing MQTT server listener: {}", err.getMessage());
                        return Future.succeededFuture();
                    }));
        }
        if (listenerCloseFutures.isEmpty()) {
            return Future.succeededFuture();
        }
        return Future.join(listenerCloseFutures).mapEmpty();
    }

    private Future<Void> awaitQoSDrain() {
        long drainTimeoutMs = appConfig != null ? appConfig.getDrainTimeoutMs() : 0L;
        if (drainTimeoutMs <= 0L || isDrainComplete()) {
            return Future.succeededFuture();
        }

        Promise<Void> drainPromise = Promise.promise();
        AtomicBoolean completed = new AtomicBoolean(false);
        long[] pollTimerId = new long[] { -1L };
        long[] timeoutTimerId = new long[] { -1L };

        Runnable completeDrain = () -> {
            if (completed.compareAndSet(false, true)) {
                drainCheckCallback = null;
                if (pollTimerId[0] != -1L) {
                    vertx.cancelTimer(pollTimerId[0]);
                }
                if (timeoutTimerId[0] != -1L) {
                    vertx.cancelTimer(timeoutTimerId[0]);
                }
                drainPromise.tryComplete();
            }
        };

        Runnable check = () -> {
            if (isDrainComplete()) {
                log.info("Inflight QoS 1/2 handshakes drained cleanly for verticle: {}", deploymentID());
                completeDrain.run();
            }
        };

        drainCheckCallback = check;
        pollTimerId[0] = vertx.setPeriodic(DRAIN_POLL_INTERVAL_MS, id -> check.run());
        timeoutTimerId[0] = vertx.setTimer(drainTimeoutMs, id -> {
            if (!isDrainComplete()) {
                log.warn("QoS drain timeout ({}ms) expired with {} pending handshakes remaining for verticle: {}",
                        drainTimeoutMs, countPendingQoS(), deploymentID());
            }
            completeDrain.run();
        });

        // Re-check immediately in case handshakes finished while setting up timers
        check.run();

        return drainPromise.future();
    }

    private Future<Void> finishStop() {
        if (retryScheduler != null) {
            retryScheduler.stop();
        }

        // Close remaining client connections gracefully without triggering spurious LWT floods
        closingEndpoints.set(true);
        List<ClientSession> remainingSessions = new ArrayList<>(localSessions.values());
        localSessions.clear();
        for (ClientSession session : remainingSessions) {
            if (session == null) {
                continue;
            }
            session.setWillMessage(null);
            if (sessionManager != null && session.getClientId() != null) {
                sessionManager.clearWillMessage(session.getClientId(), session.getConnectionId());
                if (!session.isCleanSession()) {
                    sessionManager.disconnectSession(session);
                }
            }
            MqttEndpoint ep = session.getEndpoint();
            if (ep != null && ep.isConnected()) {
                ep.close();
            }
        }
        activeReleaseCallbacks.forEach(Runnable::run);
        activeReleaseCallbacks.clear();

        Future<Void> kafkaCloseFuture = publishHandler != null
                ? publishHandler.closeKafkaPublisher().recover(err -> {
                    log.warn("Error closing Kafka publisher during stop: {}", err.getMessage());
                    return Future.succeededFuture();
                })
                : Future.succeededFuture();

        return kafkaCloseFuture.onComplete(ar -> {
            // Close Pub/Sub connections and local manager resources only after draining and Kafka flush
            if (ownsSharedManagers) {
                if (clusterRouter != null) {
                    clusterRouter.stop();
                }
                if (sessionManager instanceof RedisSessionManager) {
                    ((RedisSessionManager) sessionManager).stop();
                }
                if (subscriptionManager != null) {
                    subscriptionManager.stop();
                }
            }
            if (routeManager != null) {
                routeManager.stop();
            }
            if (aclProvider instanceof RedisAclProvider) {
                ((RedisAclProvider) aclProvider).stop();
            }
            if (ownsRetainStore && retainMessageStore instanceof RedisRetainMessageStore) {
                ((RedisRetainMessageStore) retainMessageStore).stop();
            }
        });
    }

    private boolean isDrainComplete() {
        return !hasPendingQoS() && pendingPersistOps.get() <= 0;
    }

    private boolean hasPendingQoS() {
        for (ClientSession session : localSessions.values()) {
            if (session == null) {
                continue;
            }
            if ((session.getPendingQoS1() != null && !session.getPendingQoS1().isEmpty())
                    || (session.getPendingQoS2() != null && !session.getPendingQoS2().isEmpty())
                    || (session.getInboundQoS2() != null && !session.getInboundQoS2().isEmpty())) {
                return true;
            }
        }
        return false;
    }

    private int countPendingQoS() {
        int count = 0;
        for (ClientSession session : localSessions.values()) {
            if (session == null) {
                continue;
            }
            if (session.getPendingQoS1() != null) {
                count += session.getPendingQoS1().size();
            }
            if (session.getPendingQoS2() != null) {
                count += session.getPendingQoS2().size();
            }
            if (session.getInboundQoS2() != null) {
                count += session.getInboundQoS2().size();
            }
        }
        return count;
    }

    private void notifyDrainCheck() {
        Runnable callback = drainCheckCallback;
        if (callback != null) {
            callback.run();
        }
    }

    public boolean isDraining() {
        return draining.get();
    }

    // Package-private accessors for testing
    MqttServer getMqttServer() {
        return mqttServer;
    }

    MqttServer getSslServer() {
        return sslServer;
    }

    MqttServer getWsServer() {
        return wsServer;
    }

    RetainMessageStore getRetainMessageStore() {
        return retainMessageStore;
    }

    void setAppConfigForTest(AppConfig config) {
        this.appConfig = config;
    }

    void setServersForTest(MqttServer mqttServer, MqttServer sslServer, MqttServer wsServer) {
        this.mqttServer = mqttServer;
        this.sslServer = sslServer;
        this.wsServer = wsServer;
    }

    void addStartedServerForTest(MqttServer server) {
        if (server != null) {
            this.startedServers.add(server);
        }
    }

    void putLocalSessionForTest(ClientSession session) {
        if (session != null && session.getClientId() != null) {
            this.localSessions.put(session.getClientId(), session);
        }
    }

    void setRuntimeDependenciesForTest(SessionManager sessionManager, OutboundMessageDelivery outboundDelivery,
            MessageRetryScheduler retryScheduler, PublishHandler publishHandler, DisconnectHandler disconnectHandler) {
        this.sessionManager = sessionManager;
        this.outboundDelivery = outboundDelivery;
        this.retryScheduler = retryScheduler;
        this.publishHandler = publishHandler;
        this.disconnectHandler = disconnectHandler;
    }

    void handleEndpointForTest(MqttEndpoint endpoint) {
        handleEndpoint(endpoint);
    }

    void handlePubackForTest(MqttEndpoint endpoint, ClientSession session, int messageId) {
        handlePuback(endpoint, session, messageId);
    }

    void handlePubrecForTest(MqttEndpoint endpoint, ClientSession session, int messageId) {
        handlePubrec(endpoint, session, messageId);
    }

    void handlePubrelForTest(MqttEndpoint endpoint, ClientSession session, int messageId) {
        handlePubrel(endpoint, session, messageId);
    }

    void handlePubcompForTest(MqttEndpoint endpoint, ClientSession session, int messageId) {
        handlePubcomp(endpoint, session, messageId);
    }

    private void initializeManagers() {
        // Use injected node-shared managers when provided; fall back to local creation if standalone
        if (sessionManager == null) {
            sessionManager = SessionManager.create(vertx, appConfig);
            if (sessionManager instanceof org.dynabot.session.RedisSessionManager) {
                ((org.dynabot.session.RedisSessionManager) sessionManager).subscribeToKickCommands();
            }
        }

        if (subscriptionManager == null) {
            subscriptionManager = SubscriptionManager.create(vertx, appConfig);
            if (appConfig.isRedisEnabled()) {
                subscriptionManager.setRedisClient(ResilientRedisClient.getShared(vertx, appConfig));
                log.info("SubscriptionManager configured with shared ResilientRedisClient");
            }
        }

        // Use injected node-shared retain message store when provided; fall back to local creation if standalone
        if (retainMessageStore == null) {
            retainMessageStore = RetainMessageStore.create(vertx, appConfig);
        }

        // Initialize shared outbound delivery helper
        outboundDelivery = new OutboundMessageDelivery(sessionManager, appConfig);

        // Initialize offline message store
        offlineMessageStore = OfflineMessageStore.create(vertx, appConfig);

        // Initialize message retry scheduler wired to active local sessions
        retryScheduler = new MessageRetryScheduler(vertx, sessionManager, appConfig,
                localSessions::values, outboundDelivery);
        retryScheduler.start();

        // Initialize auth provider
        authProvider = AuthProvider.create(vertx, appConfig);

        // Use injected node-shared cluster router when provided
        if (clusterRouter == null) {
            clusterRouter = new ClusterMessageRouter(vertx, sessionManager, subscriptionManager, appConfig);
        }

        // Initialize ACL provider
        aclProvider = AclProvider.create(vertx, appConfig);

        // Wire ACL and outbound QoS delivery into cluster router
        clusterRouter.setAclProvider(aclProvider);
        clusterRouter.setOutboundDelivery(outboundDelivery);

        // Initialize shared rate limiter across all verticle instances
        rateLimiter = ConnectionRateLimiter.getSharedInstance(appConfig);

        log.debug("Managers initialized for verticle: {}", verticleId);
    }

    private void initializeHandlers() {
        // Initialize route manager for Kafka routing
        this.routeManager = null;
        if (appConfig.isRedisEnabled() && appConfig.isKafkaEnabled()) {
            this.routeManager = new RouteManager(vertx, appConfig);
        }

        connectHandler = new ConnectHandler(vertx, sessionManager, subscriptionManager, appConfig, authProvider,
                aclProvider, outboundDelivery, offlineMessageStore);
        publishHandler = new PublishHandler(vertx, sessionManager, subscriptionManager, appConfig, retainMessageStore,
                clusterRouter, aclProvider, this.routeManager, outboundDelivery, offlineMessageStore);
        subscribeHandler = new SubscribeHandler(vertx, sessionManager, subscriptionManager, retainMessageStore,
                aclProvider, outboundDelivery);
        disconnectHandler = new DisconnectHandler(vertx, sessionManager, subscriptionManager, publishHandler);

        log.debug("Handlers initialized");
    }

    private void withClientMdc(String clientId, Runnable action) {
        if (appConfig != null) {
            MDC.put("nodeId", appConfig.getNodeName());
        }
        if (clientId != null && !clientId.isEmpty()) {
            MDC.put("clientId", clientId);
        }
        try {
            action.run();
        } finally {
            MDC.remove("clientId");
        }
    }

    private void handleEndpoint(MqttEndpoint endpoint) {
        String clientId = endpoint.clientIdentifier();
        withClientMdc(clientId, () -> {
            String remoteAddr = endpoint.remoteAddress() != null ? endpoint.remoteAddress().toString() : "unknown";

            log.debug("New MQTT connection from: {}, clientId: {}",
                    remoteAddr, clientId);

            // Reject late connections once shutdown draining has started
            if (draining.get()) {
                org.dynabot.metrics.MetricsVerticle.incrementRejectedConnections();
                log.info("Connection rejected because broker is draining: {} clientId={}",
                        remoteAddr, clientId);
                try {
                    endpoint.reject(MqttConnectReturnCode.CONNECTION_REFUSED_SERVER_UNAVAILABLE);
                } catch (IllegalStateException e) {
                    log.debug("Endpoint already closed");
                }
                return;
            }

            // Check rate limit before accepting connection
            if (!rateLimiter.allowConnection(remoteAddr)) {
                org.dynabot.metrics.MetricsVerticle.incrementRejectedConnections();
                log.warn("Connection rejected due to rate limit: {} clientId={}",
                        remoteAddr, clientId);
                try {
                    endpoint.reject(MqttConnectReturnCode.CONNECTION_REFUSED_SERVER_UNAVAILABLE);
                } catch (IllegalStateException e) {
                    log.debug("Endpoint already closed");
                }
                return;
            }

            // Create an idempotent release callback for this endpoint's rate limiter slot
            AtomicBoolean slotReleased = new AtomicBoolean(false);
            Runnable[] releaseRef = new Runnable[1];
            Runnable releaseSlot = () -> {
                if (slotReleased.compareAndSet(false, true)) {
                    activeReleaseCallbacks.remove(releaseRef[0]);
                    rateLimiter.connectionClosed(remoteAddr);
                }
            };
            releaseRef[0] = releaseSlot;
            activeReleaseCallbacks.add(releaseSlot);

            // Release slot if socket closes before ConnectHandler finishes
            endpoint.closeHandler(v -> releaseSlot.run());

            // Let ConnectHandler handle accept - do NOT accept here
            connectHandler.handle(endpoint, localSessions, verticleId)
                    .onSuccess(session -> withClientMdc(session.getClientId(), () -> {
                        activeConnections.incrementAndGet();
                        org.dynabot.metrics.MetricsVerticle.incrementActiveConnections();
                        setupEndpointHandlers(endpoint, session, releaseSlot);
                        log.info("Client connected: {} (active: {})",
                                session.getClientId(), activeConnections.get());
                    }))
                    .onFailure(err -> withClientMdc(clientId, () -> {
                        releaseSlot.run();
                        org.dynabot.metrics.MetricsVerticle.incrementRejectedConnections();
                        log.warn("Client connection rejected: {} - {}",
                                clientId, err.getMessage());
                        try {
                            endpoint.reject(MqttConnectReturnCode.CONNECTION_REFUSED_SERVER_UNAVAILABLE);
                        } catch (IllegalStateException e) {
                            // Endpoint already accepted or closed, ignore
                            log.debug("Endpoint already closed for {}", clientId);
                        }
                    }));
        });
    }

    private void setupEndpointHandlers(MqttEndpoint endpoint, ClientSession session, Runnable releaseSlot) {
        String clientId = session.getClientId();
        AtomicBoolean disconnected = new AtomicBoolean(false);

        // Register local Event Bus listener for force disconnect from cluster/takeover
        io.vertx.core.eventbus.MessageConsumer<Object> disconnectConsumer = vertx.eventBus()
                .localConsumer("mqtt.disconnect." + clientId);

        disconnectConsumer.handler(message -> withClientMdc(clientId, () -> {
            String targetConnectionId = null;
            if (message.body() instanceof io.vertx.core.json.JsonObject) {
                targetConnectionId = ((io.vertx.core.json.JsonObject) message.body()).getString("connectionId");
            }

            // Ignore kick commands targeting a different connection epoch
            if (targetConnectionId != null && !targetConnectionId.equals(session.getConnectionId())) {
                log.debug("Ignoring stale kick for client {} (targetConnectionId={}, current={})",
                        clientId, targetConnectionId, session.getConnectionId());
                return;
            }

            if (!disconnected.compareAndSet(false, true)) {
                return;
            }
            disconnectConsumer.unregister();
            releaseSlot.run();

            log.info("Force disconnecting client {} (connectionId={})", clientId, session.getConnectionId());
            boolean removedLocal = localSessions.remove(clientId, session);
            activeConnections.decrementAndGet();
            org.dynabot.metrics.MetricsVerticle.decrementActiveConnections();

            try {
                if (endpoint.isConnected()) {
                    endpoint.close();
                }
            } catch (Exception e) {
                log.warn("Error closing endpoint for {}", clientId, e);
            }

            if (removedLocal) {
                if (targetConnectionId != null) {
                    // Superseded by a duplicate clientId takeover: remove only local active routing entries
                    // without adding the actively reconnecting client to the offline trie, and release
                    // this epoch's connection key without publishing LWT or overwriting Redis session
                    subscriptionManager.removeLocalRoutingOnly(clientId);
                    sessionManager.releaseConnection(clientId, session.getConnectionId());
                } else {
                    // Admin kick without epoch token
                    disconnectHandler.handle(endpoint, session, false)
                            .onFailure(err -> log.error("Error handling admin kick disconnect for {}: {}",
                                    clientId, err.getMessage()));
                }
            } else {
                // Already superseded locally; release only our own epoch key if still present
                sessionManager.releaseConnection(clientId, session.getConnectionId());
            }
        }));

        // PUBLISH handler
        endpoint.publishHandler(message -> withClientMdc(clientId, () -> handlePublish(endpoint, session, message)));

        // SUBSCRIBE handler
        endpoint.subscribeHandler(message -> withClientMdc(clientId, () -> handleSubscribe(endpoint, session, message)));

        // UNSUBSCRIBE handler
        endpoint.unsubscribeHandler(message -> withClientMdc(clientId, () -> handleUnsubscribe(endpoint, session, message)));

        // PINGREQ handler
        endpoint.pingHandler(v -> withClientMdc(clientId, () -> {
            log.trace("PING from: {}", clientId);
            session.touch();
            sessionManager.refreshConnectionTtl(session)
                    .onFailure(err -> log.debug("Failed to refresh connection TTL on PING for {}: {}",
                            clientId, err.getMessage()));
            // Vert.x automatically responds with PINGRESP
        }));

        // QoS 2: PUBREL handler (client sends after receiving PUBREC)
        endpoint.publishReleaseHandler(messageId -> withClientMdc(clientId, () -> handlePubrel(endpoint, session, messageId)));

        // QoS 2: PUBCOMP handler (client sends after receiving PUBREL)
        endpoint.publishCompletionHandler(messageId -> withClientMdc(clientId, () -> handlePubcomp(endpoint, session, messageId)));

        // QoS 1: PUBACK handler (confirmation from client for QoS 1 messages we sent)
        endpoint.publishAcknowledgeHandler(messageId -> withClientMdc(clientId, () -> handlePuback(endpoint, session, messageId)));

        // QoS 2: PUBREC handler (client received our QoS 2 message)
        endpoint.publishReceivedHandler(messageId -> withClientMdc(clientId, () -> handlePubrec(endpoint, session, messageId)));

        // DISCONNECT handler (graceful disconnect)
        endpoint.disconnectHandler(v -> withClientMdc(clientId, () -> {
            releaseSlot.run();
            if (disconnected.compareAndSet(false, true)) {
                disconnectConsumer.unregister();
                handleDisconnect(endpoint, session, false);
            }
        }));

        // Connection close handler (abnormal disconnect unless broker is closing endpoints during planned shutdown)
        endpoint.closeHandler(v -> withClientMdc(clientId, () -> {
            releaseSlot.run();
            if (disconnected.compareAndSet(false, true)) {
                disconnectConsumer.unregister();
                handleDisconnect(endpoint, session, !closingEndpoints.get());
            }
        }));

        // Exception handler
        endpoint.exceptionHandler(err -> withClientMdc(clientId, () -> {
            log.error("Exception for client {}: {}", clientId, err.getMessage());
            releaseSlot.run();
            if (disconnected.compareAndSet(false, true)) {
                disconnectConsumer.unregister();
                handleDisconnect(endpoint, session, !closingEndpoints.get());
            }
        }));
    }

    private void handlePublish(MqttEndpoint endpoint, ClientSession session, MqttPublishMessage message) {
        String clientId = session.getClientId();
        // Update metrics with QoS level
        org.dynabot.metrics.MetricsVerticle.incrementMessagesReceived(message.qosLevel().value());
        totalMessagesReceived.incrementAndGet();

        session.touch();
        sessionManager.refreshConnectionTtl(session)
                .onFailure(err -> log.debug("Failed to refresh connection TTL on PUBLISH for {}: {}",
                        session.getClientId(), err.getMessage()));

        log.debug("PUBLISH from {}: topic={}, qos={}, payload size={}",
                clientId, message.topicName(),
                message.qosLevel(), message.payload().length());

        publishHandler.handle(endpoint, session, message)
                .onFailure(err -> withClientMdc(clientId, () -> {
                    log.error("Failed to process PUBLISH from {}: {}",
                            clientId, err.getMessage());
                }));
    }

    private void handleSubscribe(MqttEndpoint endpoint, ClientSession session, MqttSubscribeMessage message) {
        String clientId = session.getClientId();
        session.touch();
        log.debug("SUBSCRIBE from {}: topics={}",
                clientId, message.topicSubscriptions());

        subscribeHandler.handle(endpoint, session, message)
                .onFailure(err -> withClientMdc(clientId, () -> {
                    log.error("Failed to process SUBSCRIBE from {}: {}",
                            clientId, err.getMessage());
                }));
    }

    private void handleUnsubscribe(MqttEndpoint endpoint, ClientSession session, MqttUnsubscribeMessage message) {
        String clientId = session.getClientId();
        session.touch();
        log.debug("UNSUBSCRIBE from {}: topics={}",
                clientId, message.topics());

        subscribeHandler.handleUnsubscribe(endpoint, session, message)
                .onFailure(err -> withClientMdc(clientId, () -> {
                    log.error("Failed to process UNSUBSCRIBE from {}: {}",
                            clientId, err.getMessage());
                }));
    }

    private void handleDisconnect(MqttEndpoint endpoint, ClientSession session, boolean abnormal) {
        String clientId = session.getClientId();
        log.info("Client {} disconnected (abnormal: {}, connectionId: {})",
                clientId, abnormal, session.getConnectionId());

        activeConnections.decrementAndGet();
        org.dynabot.metrics.MetricsVerticle.decrementActiveConnections();

        boolean removedLocal = localSessions.remove(clientId, session);
        if (removedLocal) {
            notifyDrainCheck();
        }
        if (!removedLocal) {
            // A newer session epoch already replaced this session on this verticle.
            // Do not evict the new session, remove its subscriptions, or publish LWT.
            log.debug("Skipping disconnect teardown for superseded session {} (connectionId={})",
                    clientId, session.getConnectionId());
            sessionManager.releaseConnection(clientId, session.getConnectionId());
            return;
        }

        disconnectHandler.handle(endpoint, session, abnormal)
                .onFailure(err -> withClientMdc(clientId, () -> {
                    log.error("Error handling disconnect for {}: {}",
                            clientId, err.getMessage());
                }));
    }
    // Metrics accessors
    public long getActiveConnections() {
        return activeConnections.get();
    }

    public long getTotalMessagesReceived() {
        return totalMessagesReceived.get();
    }

    public long getTotalMessagesSent() {
        return totalMessagesSent.get();
    }

    // ========== QoS Handler Methods ==========

    /**
     * Handle PUBACK from client (confirmation of QoS 1 message we sent)
     */
    private void handlePuback(MqttEndpoint endpoint, ClientSession session, int messageId) {
        log.trace("PUBACK from {}: messageId={}", endpoint.clientIdentifier(), messageId);
        session.touch();

        // Remove from pending QoS 1 messages
        ClientSession.PendingMessage removed = session.getPendingQoS1().remove(messageId);
        if (removed != null) {
            log.debug("QoS 1 message {} acknowledged by {}", messageId, session.getClientId());
            if (!session.isCleanSession() && sessionManager != null) {
                pendingPersistOps.incrementAndGet();
                sessionManager.removePendingMessage(session.getClientId(), 1, messageId)
                        .onFailure(err -> log.warn("Failed to remove persisted QoS 1 message {} for {}: {}",
                                messageId, session.getClientId(), err.getMessage()))
                        .onComplete(ar -> {
                            pendingPersistOps.decrementAndGet();
                            notifyDrainCheck();
                        });
            }
            if (!draining.get() && outboundDelivery != null) {
                outboundDelivery.drainQueue(session);
            }
            notifyDrainCheck();
        }
    }

    /**
     * Handle PUBREC from client (QoS 2 step 2: client received our message)
     * Transition pending entry to PUBREC_RECEIVED, refresh timestamp, and emit PUBREL.
     */
    private void handlePubrec(MqttEndpoint endpoint, ClientSession session, int messageId) {
        log.trace("PUBREC from {}: messageId={}", endpoint.clientIdentifier(), messageId);
        session.touch();

        // Transition pending QoS 2 outgoing entry to PUBREC_RECEIVED
        ClientSession.PendingMessage pending = session.getPendingQoS2().get(messageId);
        if (pending != null) {
            pending.setState(ClientSession.DeliveryState.PUBREC_RECEIVED);
            pending.setSentAt(java.time.Instant.now());
            pending.setRetryCount(0);

            if (!session.isCleanSession() && sessionManager != null) {
                pendingPersistOps.incrementAndGet();
                sessionManager.savePendingMessage(session.getClientId(), pending)
                        .onFailure(err -> log.warn("Failed to persist PUBREC_RECEIVED state for {} message {}: {}",
                                session.getClientId(), messageId, err.getMessage()))
                        .onComplete(ar -> {
                            pendingPersistOps.decrementAndGet();
                            notifyDrainCheck();
                        });
            }

            // Send PUBREL (step 3)
            endpoint.publishRelease(messageId);
            log.debug("Sent PUBREL to {}: messageId={}", session.getClientId(), messageId);
        }
    }

    /**
     * Handle PUBREL from client (QoS 2 step 3: client releasing inbound message after we sent PUBREC)
     * Emit PUBCOMP and clear inbound QoS 2 tracking without touching outbound pendingQoS2.
     */
    private void handlePubrel(MqttEndpoint endpoint, ClientSession session, int messageId) {
        log.trace("PUBREL from {}: messageId={}", endpoint.clientIdentifier(), messageId);
        session.touch();

        // Send PUBCOMP (step 4) - inbound message delivery complete
        endpoint.publishComplete(messageId);

        // Remove only from inbound QoS 2 tracking (separate from outbound pendingQoS2)
        boolean removed = session.removeInboundQoS2(messageId);
        if (removed && !session.isCleanSession() && sessionManager != null) {
            pendingPersistOps.incrementAndGet();
            sessionManager.removeInboundQoS2(session.getClientId(), messageId)
                    .onFailure(err -> log.warn("Failed to remove persisted inbound QoS 2 ID {} for {}: {}",
                            messageId, session.getClientId(), err.getMessage()))
                    .onComplete(ar -> {
                        pendingPersistOps.decrementAndGet();
                        notifyDrainCheck();
                    });
        }
        if (removed) {
            notifyDrainCheck();
        }

        log.debug("Inbound QoS 2 delivery complete for {}: messageId={}", session.getClientId(), messageId);
    }

    /**
     * Handle PUBCOMP from client (QoS 2 step 4: final acknowledgment for outbound QoS 2)
     */
    private void handlePubcomp(MqttEndpoint endpoint, ClientSession session, int messageId) {
        log.trace("PUBCOMP from {}: messageId={}", endpoint.clientIdentifier(), messageId);
        session.touch();

        // Remove from pending QoS 2 messages - delivery complete
        ClientSession.PendingMessage removed = session.getPendingQoS2().remove(messageId);
        if (removed != null) {
            log.debug("QoS 2 message {} fully acknowledged by {}", messageId, session.getClientId());
            if (!session.isCleanSession() && sessionManager != null) {
                pendingPersistOps.incrementAndGet();
                sessionManager.removePendingMessage(session.getClientId(), 2, messageId)
                        .onFailure(err -> log.warn("Failed to remove persisted QoS 2 message {} for {}: {}",
                                messageId, session.getClientId(), err.getMessage()))
                        .onComplete(ar -> {
                            pendingPersistOps.decrementAndGet();
                            notifyDrainCheck();
                        });
            }
            if (!draining.get() && outboundDelivery != null) {
                outboundDelivery.drainQueue(session);
            }
            notifyDrainCheck();
        }
    }
}
