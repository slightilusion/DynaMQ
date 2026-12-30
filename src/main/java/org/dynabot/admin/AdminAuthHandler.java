package org.dynabot.admin;

import io.vertx.core.Handler;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;
import lombok.extern.slf4j.Slf4j;
import org.dynabot.config.AdminApiKey;
import org.dynabot.config.AdminRole;
import org.dynabot.config.AppConfig;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;

/**
 * Admin API Authentication and RBAC Authorization Handler.
 * Validates API Key from the X-API-Key header using constant-time comparison,
 * attaches non-secret actor metadata to the RoutingContext, and enforces
 * role-based method permissions (ADMIN = full access, VIEWER = read-only).
 */
@Slf4j
public class AdminAuthHandler implements Handler<RoutingContext> {

    public static final String CTX_ACTOR_NAME = "admin.actor.name";
    public static final String CTX_ACTOR_ROLE = "admin.actor.role";

    private static final String API_KEY_HEADER = "X-API-Key";

    private final boolean enabled;
    private final List<AdminApiKey> apiKeys;

    public AdminAuthHandler(AppConfig config) {
        this.enabled = config.isAdminAuthEnabled();
        this.apiKeys = config.getAdminApiKeys();

        if (enabled) {
            log.info("Admin API authentication enabled ({} configured key(s))", apiKeys.size());
        } else {
            log.warn("Admin API authentication DISABLED - API is publicly accessible");
        }
    }

    @Override
    public void handle(RoutingContext ctx) {
        if (!enabled) {
            ctx.put(CTX_ACTOR_NAME, "anonymous");
            ctx.put(CTX_ACTOR_ROLE, AdminRole.ADMIN.name());
            ctx.next();
            return;
        }

        // Check API key from X-API-Key header only
        String providedKey = ctx.request().getHeader(API_KEY_HEADER);

        if (providedKey == null || providedKey.isEmpty()) {
            log.warn("Admin API access denied - no API key provided from {}",
                    ctx.request().remoteAddress());
            ctx.response()
                    .setStatusCode(401)
                    .putHeader("Content-Type", "application/json")
                    .end(new JsonObject()
                            .put("error", true)
                            .put("message", "API key required. Provide via X-API-Key header")
                            .encode());
            return;
        }

        AdminApiKey matchedKey = resolveApiKey(providedKey);
        if (matchedKey == null) {
            log.warn("Admin API access denied - invalid API key from {}",
                    ctx.request().remoteAddress());
            ctx.response()
                    .setStatusCode(401)
                    .putHeader("Content-Type", "application/json")
                    .end(new JsonObject()
                            .put("error", true)
                            .put("message", "Invalid API key")
                            .encode());
            return;
        }

        // Attach non-secret actor metadata for downstream handlers and audit logging
        ctx.put(CTX_ACTOR_NAME, matchedKey.name());
        ctx.put(CTX_ACTOR_ROLE, matchedKey.role().name());

        // Enforce RBAC role policy
        if (matchedKey.role() == AdminRole.VIEWER && !isReadOnlyMethod(ctx.request().method())) {
            log.warn("Admin API write denied for VIEWER actor '{}' on {} {} from {}",
                    matchedKey.name(), ctx.request().method(), ctx.request().path(),
                    ctx.request().remoteAddress());
            ctx.response()
                    .setStatusCode(403)
                    .putHeader("Content-Type", "application/json")
                    .end(new JsonObject()
                            .put("error", true)
                            .put("code", "FORBIDDEN")
                            .put("message", "Insufficient permissions: VIEWER role is read-only")
                            .encode());
            return;
        }

        // API key valid and authorized, continue to next handler
        ctx.next();
    }

    private AdminApiKey resolveApiKey(String providedKey) {
        AdminApiKey matched = null;
        for (AdminApiKey candidate : apiKeys) {
            if (isApiKeyMatch(candidate.key(), providedKey) && matched == null) {
                matched = candidate;
            }
        }
        return matched;
    }

    static boolean isReadOnlyMethod(HttpMethod method) {
        return method == HttpMethod.GET || method == HttpMethod.HEAD || method == HttpMethod.OPTIONS;
    }

    static boolean isApiKeyMatch(String expectedKey, String providedKey) {
        if (expectedKey == null || expectedKey.isEmpty() || providedKey == null || providedKey.isEmpty()) {
            return false;
        }
        return MessageDigest.isEqual(
                expectedKey.getBytes(StandardCharsets.UTF_8),
                providedKey.getBytes(StandardCharsets.UTF_8));
    }
}
