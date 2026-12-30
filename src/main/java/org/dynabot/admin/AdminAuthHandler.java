package org.dynabot.admin;

import io.vertx.core.Handler;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;
import lombok.extern.slf4j.Slf4j;
import org.dynabot.config.AppConfig;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Admin API Authentication Handler.
 * Validates API Key from the X-API-Key header using constant-time comparison.
 */
@Slf4j
public class AdminAuthHandler implements Handler<RoutingContext> {

    private static final String API_KEY_HEADER = "X-API-Key";

    private final boolean enabled;
    private final String apiKey;

    public AdminAuthHandler(AppConfig config) {
        this.enabled = config.isAdminAuthEnabled();
        this.apiKey = config.getAdminApiKey();

        if (enabled) {
            log.info("Admin API authentication enabled");
        } else {
            log.warn("Admin API authentication DISABLED - API is publicly accessible");
        }
    }

    @Override
    public void handle(RoutingContext ctx) {
        if (!enabled) {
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

        if (!isApiKeyMatch(apiKey, providedKey)) {
            log.warn("Admin API access denied - invalid API key from {}",
                    ctx.request().remoteAddress());
            ctx.response()
                    .setStatusCode(403)
                    .putHeader("Content-Type", "application/json")
                    .end(new JsonObject()
                            .put("error", true)
                            .put("message", "Invalid API key")
                            .encode());
            return;
        }

        // API key valid, continue to next handler
        ctx.next();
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
