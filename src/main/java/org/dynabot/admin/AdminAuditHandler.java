package org.dynabot.admin;

import io.vertx.core.Handler;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;
import lombok.extern.slf4j.Slf4j;

import java.time.Instant;
import java.util.UUID;

/**
 * Audit logging middleware for mutating Admin API requests (POST, PUT, DELETE, PATCH).
 * Hooks into response completion via {@link RoutingContext#addBodyEndHandler} and records
 * sanitized operational metadata without ever persisting API keys, passwords, or request bodies.
 */
@Slf4j
public class AdminAuditHandler implements Handler<RoutingContext> {

    private static final String ADMIN_API_PREFIX = "/api/admin/";

    private final AdminAuditStore auditStore;

    public AdminAuditHandler(AdminAuditStore auditStore) {
        this.auditStore = auditStore;
    }

    @Override
    public void handle(RoutingContext ctx) {
        HttpMethod method = ctx.request().method();
        if (!isMutatingMethod(method)) {
            ctx.next();
            return;
        }

        // Capture sanitized path and target resource before downstream mutation
        String path = ctx.request().path() != null ? ctx.request().path() : "";
        String resource = deriveTargetResource(path, ctx);

        ctx.addBodyEndHandler(v -> {
            String actor = ctx.get(AdminAuthHandler.CTX_ACTOR_NAME);
            if (actor == null || actor.isBlank()) {
                actor = "unauthenticated";
            }
            String role = ctx.get(AdminAuthHandler.CTX_ACTOR_ROLE);
            if (role == null || role.isBlank()) {
                role = "NONE";
            }

            int statusCode = ctx.response().getStatusCode();
            String outcome = classifyOutcome(statusCode);

            JsonObject entry = new JsonObject()
                    .put("id", UUID.randomUUID().toString())
                    .put("timestamp", Instant.now().toString())
                    .put("actor", actor)
                    .put("role", role)
                    .put("method", method.name())
                    .put("path", path)
                    .put("resource", resource)
                    .put("statusCode", statusCode)
                    .put("outcome", outcome);

            auditStore.record(entry);
        });

        ctx.next();
    }

    static boolean isMutatingMethod(HttpMethod method) {
        return method == HttpMethod.POST
                || method == HttpMethod.PUT
                || method == HttpMethod.DELETE
                || method == HttpMethod.PATCH;
    }

    static String classifyOutcome(int statusCode) {
        if (statusCode >= 200 && statusCode < 400) {
            return "SUCCESS";
        }
        if (statusCode == 401 || statusCode == 403) {
            return "DENIED";
        }
        return "FAILURE";
    }

    static String deriveTargetResource(String path, RoutingContext ctx) {
        String resource = path.startsWith(ADMIN_API_PREFIX)
                ? path.substring(ADMIN_API_PREFIX.length())
                : path;
        if ("retained".equals(resource) && ctx != null && ctx.request() != null) {
            String topicParam = ctx.request().getParam("topic");
            if (topicParam != null && !topicParam.isBlank()) {
                return "retained/" + topicParam;
            }
        }
        return resource;
    }
}
