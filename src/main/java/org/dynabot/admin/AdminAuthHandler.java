package org.dynabot.admin;

import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;
import lombok.extern.slf4j.Slf4j;
import org.dynabot.config.AdminApiKey;
import org.dynabot.config.AdminRole;
import org.dynabot.config.AppConfig;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * Admin API Authentication and RBAC Authorization Handler.
 * Validates API Key from the X-API-Key header using constant-time comparison,
 * tracks consecutive authentication failures per client IP with temporary lockout/backoff,
 * attaches non-secret actor metadata to the RoutingContext, and enforces
 * role-based method permissions (ADMIN = full access, VIEWER = read-only).
 */
@Slf4j
public class AdminAuthHandler implements Handler<RoutingContext> {

    public static final String CTX_ACTOR_NAME = "admin.actor.name";
    public static final String CTX_ACTOR_ROLE = "admin.actor.role";

    private static final String API_KEY_HEADER = "X-API-Key";

    private final Vertx vertx;
    private final boolean enabled;
    private final List<AdminApiKey> apiKeys;
    private final boolean lockoutEnabled;
    private final int maxFailures;
    private final long failureWindowMs;
    private final long lockoutDurationMs;
    private final long maxLockoutDurationMs;
    private final int maxTrackedIps;
    private final ClientIpResolver ipResolver;
    private final LongSupplier clockMs;

    private final ConcurrentHashMap<String, FailureState> failureStates = new ConcurrentHashMap<>();
    private Long evictionTimerId;

    public AdminAuthHandler(AppConfig config) {
        this(null, config, System::currentTimeMillis);
    }

    public AdminAuthHandler(Vertx vertx, AppConfig config) {
        this(vertx, config, System::currentTimeMillis);
    }

    AdminAuthHandler(Vertx vertx, AppConfig config, LongSupplier clockMs) {
        this.vertx = vertx;
        this.enabled = config.isAdminAuthEnabled();
        this.apiKeys = config.getAdminApiKeys();
        this.lockoutEnabled = config.isAdminAuthLockoutEnabled();
        this.maxFailures = config.getAdminAuthLockoutMaxFailures();
        this.failureWindowMs = config.getAdminAuthLockoutFailureWindowSeconds() * 1000L;
        this.lockoutDurationMs = config.getAdminAuthLockoutDurationSeconds() * 1000L;
        this.maxLockoutDurationMs = config.getAdminAuthLockoutMaxDurationSeconds() * 1000L;
        this.maxTrackedIps = config.getAdminAuthLockoutMaxTrackedIps();
        this.ipResolver = new ClientIpResolver(config.getAdminHttpRateLimitTrustedProxies());
        this.clockMs = clockMs != null ? clockMs : System::currentTimeMillis;

        if (enabled) {
            log.info("Admin API authentication enabled ({} configured key(s), lockout={})",
                    apiKeys.size(), lockoutEnabled);
            if (lockoutEnabled && vertx != null) {
                long sweepIntervalMs = Math.max(10_000L, Math.min(60_000L, failureWindowMs));
                this.evictionTimerId = vertx.setPeriodic(sweepIntervalMs, id -> evictExpiredLockouts());
            }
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

        String clientIp = ipResolver.resolveClientIp(ctx);
        long now = clockMs.getAsLong();

        // Check per-IP temporary lockout before evaluating credentials
        if (lockoutEnabled) {
            long retryAfterSeconds = getActiveLockoutRetryAfterSeconds(clientIp, now);
            if (retryAfterSeconds > 0) {
                log.warn("Admin API access blocked - IP {} is temporarily locked out (retryAfter={}s)",
                        clientIp, retryAfterSeconds);
                sendLockoutResponse(ctx, retryAfterSeconds);
                return;
            }
        }

        // Check API key from X-API-Key header only
        String providedKey = ctx.request().getHeader(API_KEY_HEADER);

        if (providedKey == null || providedKey.isEmpty()) {
            log.warn("Admin API access denied - no API key provided from {}", clientIp);
            long retryAfter = lockoutEnabled ? recordAuthFailure(clientIp, now) : 0L;
            if (retryAfter > 0) {
                sendLockoutResponse(ctx, retryAfter);
                return;
            }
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
            log.warn("Admin API access denied - invalid API key from {}", clientIp);
            long retryAfter = lockoutEnabled ? recordAuthFailure(clientIp, now) : 0L;
            if (retryAfter > 0) {
                sendLockoutResponse(ctx, retryAfter);
                return;
            }
            ctx.response()
                    .setStatusCode(401)
                    .putHeader("Content-Type", "application/json")
                    .end(new JsonObject()
                            .put("error", true)
                            .put("message", "Invalid API key")
                            .encode());
            return;
        }

        // Clear consecutive failure counter on successful authentication
        if (lockoutEnabled) {
            failureStates.remove(clientIp);
        }

        // Attach non-secret actor metadata for downstream handlers and audit logging
        ctx.put(CTX_ACTOR_NAME, matchedKey.name());
        ctx.put(CTX_ACTOR_ROLE, matchedKey.role().name());

        // Enforce RBAC role policy
        if (matchedKey.role() == AdminRole.VIEWER && !isReadOnlyMethod(ctx.request().method())) {
            log.warn("Admin API write denied for VIEWER actor '{}' on {} {} from {}",
                    matchedKey.name(), ctx.request().method(), ctx.request().path(), clientIp);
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

    private void sendLockoutResponse(RoutingContext ctx, long retryAfterSeconds) {
        ctx.response()
                .setStatusCode(429)
                .putHeader("Content-Type", "application/json")
                .putHeader("Retry-After", String.valueOf(retryAfterSeconds))
                .end(new JsonObject()
                        .put("error", true)
                        .put("code", "AUTH_LOCKED_OUT")
                        .put("message", "Too many failed authentication attempts. Please retry later.")
                        .put("retryAfterSeconds", retryAfterSeconds)
                        .encode());
    }

    private long getActiveLockoutRetryAfterSeconds(String clientIp, long nowMs) {
        FailureState state = failureStates.get(clientIp);
        if (state == null) {
            return 0L;
        }
        synchronized (state) {
            if (state.lockedUntilMs > nowMs) {
                long remainingMs = state.lockedUntilMs - nowMs;
                return Math.max(1L, (remainingMs + 999L) / 1000L);
            }
            return 0L;
        }
    }

    /**
     * Record a failed authentication attempt for the given IP.
     *
     * @return non-zero Retry-After seconds if this failure triggered a lockout, otherwise 0
     */
    private long recordAuthFailure(String clientIp, long nowMs) {
        if (!failureStates.containsKey(clientIp) && failureStates.size() >= maxTrackedIps) {
            evictExpiredLockouts(nowMs);
            if (failureStates.size() >= maxTrackedIps) {
                evictOldestState();
            }
        }

        final long[] retryAfterHolder = new long[1];
        failureStates.compute(clientIp, (ip, existing) -> {
            if (existing == null) {
                FailureState created = new FailureState(nowMs);
                created.consecutiveFailures = 1;
                created.lastFailureMs = nowMs;
                if (created.consecutiveFailures >= maxFailures) {
                    applyLockout(created, nowMs, retryAfterHolder);
                }
                return created;
            }
            synchronized (existing) {
                // If previous failure window expired and not locked out, reset consecutive counter
                if (existing.lockedUntilMs <= nowMs && nowMs - existing.windowStartMs >= failureWindowMs) {
                    existing.windowStartMs = nowMs;
                    existing.consecutiveFailures = 1;
                    existing.lockoutCount = 0;
                } else {
                    existing.consecutiveFailures++;
                }
                existing.lastFailureMs = nowMs;
                if (existing.consecutiveFailures >= maxFailures) {
                    applyLockout(existing, nowMs, retryAfterHolder);
                }
                return existing;
            }
        });
        return retryAfterHolder[0];
    }

    private void applyLockout(FailureState state, long nowMs, long[] retryAfterHolder) {
        int shift = Math.min(state.lockoutCount, 10);
        long computedMs;
        if (lockoutDurationMs > maxLockoutDurationMs >>> shift) {
            computedMs = maxLockoutDurationMs;
        } else {
            computedMs = Math.min(maxLockoutDurationMs, lockoutDurationMs << shift);
        }
        state.lockedUntilMs = nowMs + computedMs;
        state.lockoutCount++;
        state.consecutiveFailures = 0;
        state.windowStartMs = nowMs;
        retryAfterHolder[0] = Math.max(1L, (computedMs + 999L) / 1000L);
    }

    public void evictExpiredLockouts() {
        evictExpiredLockouts(clockMs.getAsLong());
    }

    void evictExpiredLockouts(long nowMs) {
        failureStates.entrySet().removeIf(entry -> {
            FailureState state = entry.getValue();
            synchronized (state) {
                boolean lockoutExpired = state.lockedUntilMs <= nowMs;
                boolean windowExpired = nowMs - state.lastFailureMs >= failureWindowMs;
                return lockoutExpired && windowExpired;
            }
        });
    }

    private void evictOldestState() {
        String oldestKey = null;
        long oldestSeen = Long.MAX_VALUE;
        Iterator<Map.Entry<String, FailureState>> it = failureStates.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, FailureState> entry = it.next();
            FailureState state = entry.getValue();
            long seen;
            synchronized (state) {
                seen = state.lastFailureMs;
            }
            if (seen < oldestSeen) {
                oldestSeen = seen;
                oldestKey = entry.getKey();
            }
        }
        if (oldestKey != null) {
            failureStates.remove(oldestKey);
        }
    }

    public int getTrackedIpCount() {
        return failureStates.size();
    }

    public void stop() {
        if (vertx != null && evictionTimerId != null) {
            vertx.cancelTimer(evictionTimerId);
            evictionTimerId = null;
        }
        failureStates.clear();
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

    private static final class FailureState {
        long windowStartMs;
        long lastFailureMs;
        long lockedUntilMs;
        int consecutiveFailures;
        int lockoutCount;

        FailureState(long nowMs) {
            this.windowStartMs = nowMs;
            this.lastFailureMs = nowMs;
        }
    }
}
