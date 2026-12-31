package org.dynabot.admin;

import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;
import lombok.extern.slf4j.Slf4j;
import org.dynabot.config.AppConfig;

import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * Local per-IP HTTP rate limiter middleware for {@code /api/admin/*} routes.
 * Enforces a bounded in-memory tracking map with periodic TTL eviction to prevent
 * memory exhaustion and returns HTTP 429 with {@code Retry-After} when exceeded.
 */
@Slf4j
public class AdminHttpRateLimiter implements Handler<RoutingContext> {

    private final Vertx vertx;
    private final boolean enabled;
    private final int maxRequests;
    private final long windowMs;
    private final int maxTrackedIps;
    private final ClientIpResolver ipResolver;
    private final LongSupplier clockMs;

    private final ConcurrentHashMap<String, WindowEntry> buckets = new ConcurrentHashMap<>();
    private Long evictionTimerId;

    public AdminHttpRateLimiter(Vertx vertx, AppConfig config) {
        this(vertx, config, System::currentTimeMillis);
    }

    AdminHttpRateLimiter(Vertx vertx, AppConfig config, LongSupplier clockMs) {
        this.vertx = vertx;
        this.enabled = config.isAdminHttpRateLimitEnabled();
        this.maxRequests = config.getAdminHttpRateLimitMaxRequests();
        this.windowMs = config.getAdminHttpRateLimitWindowSeconds() * 1000L;
        this.maxTrackedIps = config.getAdminHttpRateLimitMaxTrackedIps();
        this.ipResolver = new ClientIpResolver(config.getAdminHttpRateLimitTrustedProxies());
        this.clockMs = clockMs != null ? clockMs : System::currentTimeMillis;

        if (enabled && vertx != null) {
            long sweepIntervalMs = Math.max(5_000L, Math.min(60_000L, windowMs));
            this.evictionTimerId = vertx.setPeriodic(sweepIntervalMs, id -> evictExpiredEntries());
            log.info("Admin HTTP rate limiting enabled: maxRequests={}, windowSeconds={}, maxTrackedIps={}",
                    maxRequests, config.getAdminHttpRateLimitWindowSeconds(), maxTrackedIps);
        } else if (!enabled) {
            log.info("Admin HTTP rate limiting disabled");
        }
    }

    @Override
    public void handle(RoutingContext ctx) {
        if (!enabled) {
            ctx.next();
            return;
        }

        String clientIp = ipResolver.resolveClientIp(ctx);
        long now = clockMs.getAsLong();

        RateLimitDecision decision = checkAndRecord(clientIp, now);
        if (!decision.allowed()) {
            long retryAfterSeconds = decision.retryAfterSeconds();
            log.warn("Admin HTTP rate limit exceeded for IP {} (retryAfter={}s)", clientIp, retryAfterSeconds);
            ctx.response()
                    .setStatusCode(429)
                    .putHeader("Content-Type", "application/json")
                    .putHeader("Retry-After", String.valueOf(retryAfterSeconds))
                    .end(new JsonObject()
                            .put("error", true)
                            .put("code", "RATE_LIMITED")
                            .put("message", "Too many requests. Please retry later.")
                            .put("retryAfterSeconds", retryAfterSeconds)
                            .encode());
            return;
        }

        ctx.next();
    }

    RateLimitDecision checkAndRecord(String clientIp, long nowMs) {
        if (!buckets.containsKey(clientIp) && buckets.size() >= maxTrackedIps) {
            evictExpiredEntries(nowMs);
            if (buckets.size() >= maxTrackedIps) {
                evictOldestEntry();
            }
        }

        final long[] retryAfterHolder = new long[1];
        final boolean[] allowedHolder = new boolean[1];

        buckets.compute(clientIp, (ip, existing) -> {
            if (existing == null || nowMs - existing.windowStartMs >= windowMs) {
                allowedHolder[0] = true;
                return new WindowEntry(nowMs, 1, nowMs);
            }
            if (existing.count >= maxRequests) {
                allowedHolder[0] = false;
                long remainingMs = (existing.windowStartMs + windowMs) - nowMs;
                retryAfterHolder[0] = Math.max(1L, (remainingMs + 999L) / 1000L);
                existing.lastSeenMs = nowMs;
                return existing;
            }
            allowedHolder[0] = true;
            existing.count++;
            existing.lastSeenMs = nowMs;
            return existing;
        });

        return new RateLimitDecision(allowedHolder[0], retryAfterHolder[0]);
    }

    public void evictExpiredEntries() {
        evictExpiredEntries(clockMs.getAsLong());
    }

    void evictExpiredEntries(long nowMs) {
        buckets.entrySet().removeIf(entry -> nowMs - entry.getValue().windowStartMs >= windowMs);
    }

    private void evictOldestEntry() {
        String oldestKey = null;
        long oldestSeen = Long.MAX_VALUE;
        Iterator<Map.Entry<String, WindowEntry>> it = buckets.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, WindowEntry> entry = it.next();
            long seen = entry.getValue().lastSeenMs;
            if (seen < oldestSeen) {
                oldestSeen = seen;
                oldestKey = entry.getKey();
            }
        }
        if (oldestKey != null) {
            buckets.remove(oldestKey);
        }
    }

    public int getTrackedIpCount() {
        return buckets.size();
    }

    public void stop() {
        if (vertx != null && evictionTimerId != null) {
            vertx.cancelTimer(evictionTimerId);
            evictionTimerId = null;
        }
        buckets.clear();
    }

    record RateLimitDecision(boolean allowed, long retryAfterSeconds) {
    }

    private static final class WindowEntry {
        final long windowStartMs;
        int count;
        long lastSeenMs;

        WindowEntry(long windowStartMs, int count, long lastSeenMs) {
            this.windowStartMs = windowStartMs;
            this.count = count;
            this.lastSeenMs = lastSeenMs;
        }
    }
}
