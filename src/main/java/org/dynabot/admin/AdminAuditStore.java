package org.dynabot.admin;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.redis.client.RedisAPI;
import io.vertx.redis.client.Response;
import lombok.extern.slf4j.Slf4j;
import org.dynabot.config.AppConfig;
import org.dynabot.session.ResilientRedisClient;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * Bounded audit log store for Admin API mutating operations.
 * Persists newest-first entries to a capped Redis List ({@code LPUSH} + {@code LTRIM})
 * at {@link #AUDIT_KEY} when Redis is enabled, with a bounded in-memory ring buffer fallback
 * when Redis is disabled.
 */
@Slf4j
public class AdminAuditStore {

    public static final String AUDIT_KEY = "dynamq:admin:audit";
    private static final int DEFAULT_LIMIT = 100;
    private static final int MAX_LIMIT = 500;

    public record AuditPage(List<JsonObject> entries, String nextCursor, boolean hasMore) {
        public AuditPage {
            entries = entries != null ? List.copyOf(entries) : List.of();
            nextCursor = (nextCursor == null || nextCursor.isBlank()) ? "0" : nextCursor;
        }
    }

    private final ResilientRedisClient redisClient;
    private final RedisAPI directRedis;
    private final int maxEntries;
    private final Deque<JsonObject> inMemoryBuffer = new ArrayDeque<>();

    public AdminAuditStore(Vertx vertx, AppConfig config) {
        this.maxEntries = Math.max(1, config.getAdminAuditMaxEntries());
        this.redisClient = config.isRedisEnabled() ? ResilientRedisClient.getShared(vertx, config) : null;
        this.directRedis = null;
    }

    /**
     * Constructor for testing with an injected RedisAPI (or null for in-memory fallback).
     */
    AdminAuditStore(AppConfig config, RedisAPI directRedis) {
        this.maxEntries = Math.max(1, config.getAdminAuditMaxEntries());
        this.redisClient = null;
        this.directRedis = directRedis;
    }

    private RedisAPI redis() {
        return directRedis != null ? directRedis : (redisClient != null ? redisClient.api() : null);
    }

    /**
     * Record an audit entry (newest first) while enforcing bounded retention.
     */
    public Future<Void> record(JsonObject entry) {
        if (entry == null) {
            return Future.succeededFuture();
        }
        RedisAPI api = redis();
        if (api != null) {
            String encoded = entry.encode();
            return api.lpush(List.of(AUDIT_KEY, encoded))
                    .compose(v -> api.ltrim(AUDIT_KEY, "0", String.valueOf(maxEntries - 1)))
                    .mapEmpty()
                    .recover(err -> {
                        log.warn("Failed to persist admin audit entry to Redis: {}", err.getMessage());
                        return Future.succeededFuture();
                    })
                    .mapEmpty();
        }

        synchronized (inMemoryBuffer) {
            inMemoryBuffer.addFirst(entry.copy());
            while (inMemoryBuffer.size() > maxEntries) {
                inMemoryBuffer.removeLast();
            }
        }
        return Future.succeededFuture();
    }

    /**
     * Retrieve audit entries newest-first using offset-based cursor pagination.
     */
    public Future<AuditPage> list(String cursor, int limit) {
        int offset = parseOffset(cursor);
        int cappedLimit = Math.max(1, Math.min(limit <= 0 ? DEFAULT_LIMIT : limit, MAX_LIMIT));

        RedisAPI api = redis();
        if (api != null) {
            // Request cappedLimit + 1 items (LRANGE is inclusive) to determine hasMore accurately
            long stop = (long) offset + cappedLimit;
            return api.lrange(AUDIT_KEY, String.valueOf(offset), String.valueOf(stop))
                    .map(response -> {
                        if (response == null || response.size() == 0) {
                            return new AuditPage(List.of(), "0", false);
                        }
                        boolean hasMore = response.size() > cappedLimit;
                        int count = Math.min(response.size(), cappedLimit);
                        List<JsonObject> entries = new ArrayList<>(count);
                        for (int i = 0; i < count; i++) {
                            Response item = response.get(i);
                            if (item == null) {
                                continue;
                            }
                            try {
                                entries.add(new JsonObject(item.toString()));
                            } catch (Exception e) {
                                log.warn("Skipping malformed audit entry at index {}: {}", offset + i, e.getMessage());
                            }
                        }
                        String nextCursor = hasMore ? String.valueOf(offset + cappedLimit) : "0";
                        return new AuditPage(entries, nextCursor, hasMore);
                    });
        }

        List<JsonObject> snapshot;
        synchronized (inMemoryBuffer) {
            snapshot = new ArrayList<>(inMemoryBuffer);
        }
        if (offset >= snapshot.size()) {
            return Future.succeededFuture(new AuditPage(List.of(), "0", false));
        }
        int end = Math.min(offset + cappedLimit, snapshot.size());
        List<JsonObject> page = new ArrayList<>(end - offset);
        for (int i = offset; i < end; i++) {
            page.add(snapshot.get(i).copy());
        }
        boolean hasMore = end < snapshot.size();
        String nextCursor = hasMore ? String.valueOf(end) : "0";
        return Future.succeededFuture(new AuditPage(page, nextCursor, hasMore));
    }

    private static int parseOffset(String cursor) {
        if (cursor == null || cursor.isBlank()) {
            return 0;
        }
        try {
            return Math.max(0, Integer.parseInt(cursor.trim()));
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
