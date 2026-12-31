package org.dynabot.admin;

import io.vertx.core.AbstractVerticle;
import io.vertx.core.Promise;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.handler.BodyHandler;
import io.vertx.ext.web.handler.CorsHandler;
import lombok.extern.slf4j.Slf4j;
import org.dynabot.config.AppConfig;
import org.dynabot.health.HealthProbeService;
import org.dynabot.retain.RetainMessageStore;
import org.slf4j.MDC;

import java.util.HashSet;
import java.util.Set;

/**
 * Admin API Verticle.
 * Provides REST API for management UI.
 */
@Slf4j
public class AdminApiVerticle extends AbstractVerticle {

    private HttpServer httpServer;
    private AppConfig appConfig;
    private AdminController adminController;
    private HealthProbeService healthProbeService;
    private RetainMessageStore retainMessageStore;
    private AdminHttpRateLimiter httpRateLimiter;
    private AdminAuthHandler authHandler;

    public AdminApiVerticle() {
    }

    public AdminApiVerticle(HealthProbeService healthProbeService) {
        this.healthProbeService = healthProbeService;
    }

    public AdminApiVerticle(HealthProbeService healthProbeService, RetainMessageStore retainMessageStore) {
        this.healthProbeService = healthProbeService;
        this.retainMessageStore = retainMessageStore;
    }

    @Override
    public void start(Promise<Void> startPromise) {
        appConfig = new AppConfig(config());
        MDC.put("nodeId", appConfig.getNodeName());

        if (healthProbeService == null) {
            healthProbeService = HealthProbeService.getShared(vertx, appConfig);
        }
        int port = appConfig.getAdminPort();

        // Create admin controller
        adminController = new AdminController(vertx, appConfig, healthProbeService, retainMessageStore, null);

        // Create router
        Router router = createRouter();

        // Create HTTP server
        HttpServerOptions options = new HttpServerOptions()
                .setPort(port)
                .setHost("0.0.0.0");

        httpServer = vertx.createHttpServer(options);
        httpServer.requestHandler(router);

        httpServer.listen()
                .onSuccess(server -> {
                    log.info("Admin API started on port {}", server.actualPort());
                    startPromise.complete();
                })
                .onFailure(err -> {
                    log.error("Failed to start Admin API", err);
                    startPromise.fail(err);
                });
    }

    @Override
    public void stop(Promise<Void> stopPromise) {
        if (httpRateLimiter != null) {
            httpRateLimiter.stop();
        }
        if (authHandler != null) {
            authHandler.stop();
        }
        if (adminController != null) {
            adminController.stop();
        }
        if (httpServer != null) {
            httpServer.close()
                    .onComplete(ar -> {
                        log.info("Admin API stopped");
                        stopPromise.complete();
                    });
        } else {
            stopPromise.complete();
        }
    }

    public int getActualPort() {
        return httpServer != null ? httpServer.actualPort() : -1;
    }

    Router createRouter() {
        Router router = Router.router(vertx);

        // CORS handler with configured origin allowlist (fail-closed: omit handler when empty
        // because Vert.x CorsHandler.create() with no origins defaults to wildcard "*")
        if (!appConfig.getAdminCorsAllowedOrigins().isEmpty()) {
            Set<String> allowedHeaders = new HashSet<>();
            allowedHeaders.add("Content-Type");
            allowedHeaders.add("Authorization");
            allowedHeaders.add("X-Requested-With");
            allowedHeaders.add("X-API-Key"); // For admin API authentication

            Set<HttpMethod> allowedMethods = new HashSet<>();
            allowedMethods.add(HttpMethod.GET);
            allowedMethods.add(HttpMethod.POST);
            allowedMethods.add(HttpMethod.PUT);
            allowedMethods.add(HttpMethod.DELETE);
            allowedMethods.add(HttpMethod.OPTIONS);

            CorsHandler corsHandler = CorsHandler.create()
                    .allowedHeaders(allowedHeaders)
                    .allowedMethods(allowedMethods);
            for (String origin : appConfig.getAdminCorsAllowedOrigins()) {
                corsHandler.addOrigin(origin);
            }
            router.route().handler(corsHandler);
        }

        // Body handler for JSON parsing with configured size limit
        router.route().handler(BodyHandler.create().setBodyLimit(appConfig.getAdminMaxBodySize()));

        // Health check (no auth required, never throttled, dependency-aware)
        router.get("/health").handler(adminController::getHealthStatus);

        // Local per-IP HTTP rate limiter ahead of AdminAuthHandler for /api/admin/*
        if (httpRateLimiter != null) {
            httpRateLimiter.stop();
        }
        httpRateLimiter = new AdminHttpRateLimiter(vertx, appConfig);
        router.route("/api/admin/*").handler(httpRateLimiter);

        // Operation audit middleware (registered before auth so denied 401/403 mutating attempts are also recorded)
        AdminAuditHandler auditHandler = new AdminAuditHandler(adminController.getAuditStore());
        router.route("/api/admin/*").handler(auditHandler);

        // Admin API authentication & RBAC handler with per-IP failure lockout
        if (authHandler != null) {
            authHandler.stop();
        }
        authHandler = new AdminAuthHandler(vertx, appConfig);
        router.route("/api/admin/*").handler(authHandler);

        // Global failure handler for unified error responses
        router.route("/api/*").failureHandler(ctx -> {
            Throwable failure = ctx.failure();
            int statusCode = ctx.statusCode();

            if (statusCode < 400) {
                statusCode = 500;
            }

            String message = (failure != null && failure.getMessage() != null && !failure.getMessage().isBlank())
                    ? failure.getMessage()
                    : (statusCode == 413 ? "Request entity too large" : "Unknown error");
            log.error("API error: {} - {}", statusCode, message, failure);

            ctx.response()
                    .setStatusCode(statusCode)
                    .putHeader("Content-Type", "application/json")
                    .end(new JsonObject()
                            .put("error", true)
                            .put("message", message)
                            .encode());
        });

        // Admin API routes
        router.get("/api/admin/dashboard").handler(adminController::getDashboard);
        router.get("/api/admin/clients").handler(adminController::getClients);
        router.get("/api/admin/clients/:clientId").handler(adminController::getClientDetail);
        router.delete("/api/admin/clients/:clientId").handler(adminController::kickClient);
        router.get("/api/admin/subscriptions").handler(adminController::getSubscriptions);
        router.get("/api/admin/cluster/nodes").handler(adminController::getClusterNodes);
        router.get("/api/admin/acl/rules").handler(adminController::getAclRules);
        router.post("/api/admin/acl/rules").handler(adminController::addAclRule);
        router.delete("/api/admin/acl/rules/:ruleId").handler(adminController::deleteAclRule);

        // Data Routes API
        router.get("/api/admin/routes").handler(adminController::getRoutes);
        router.post("/api/admin/routes").handler(adminController::addRoute);
        router.put("/api/admin/routes/:routeId").handler(adminController::updateRoute);
        router.delete("/api/admin/routes/:routeId").handler(adminController::deleteRoute);
        router.put("/api/admin/routes/:routeId/toggle").handler(adminController::toggleRoute);

        // Kafka Config API
        router.get("/api/admin/kafka/config").handler(adminController::getKafkaConfig);
        router.get("/api/admin/kafka/status").handler(adminController::getKafkaStatus);

        // Metrics & Health API
        router.get("/api/admin/metrics/realtime").handler(adminController::getRealtimeMetrics);
        router.get("/api/admin/health").handler(adminController::getHealthStatus);

        // Retained Messages API
        router.get("/api/admin/retained").handler(adminController::getRetainedMessages);
        router.delete("/api/admin/retained").handler(adminController::deleteRetainedMessage);
        router.delete("/api/admin/retained/*").handler(adminController::deleteRetainedMessage);

        // MQTT Users API
        router.get("/api/admin/users").handler(adminController::getUsers);
        router.post("/api/admin/users").handler(adminController::createUser);
        router.delete("/api/admin/users/:username").handler(adminController::deleteUser);

        // Operation Audit Log API
        router.get("/api/admin/audit").handler(adminController::getAuditLogs);

        // TLS Certificate Reload API (ADMIN only via RBAC)
        router.post("/api/admin/tls/reload").handler(adminController::reloadTls);

        log.info("Admin API routes registered");
        return router;
    }
}
