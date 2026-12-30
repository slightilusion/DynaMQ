package org.dynabot.mqtt;

import lombok.extern.slf4j.Slf4j;
import org.dynabot.config.AppConfig;

import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Connection Rate Limiter.
 * Limits total connections, connections per IP, and overall connection rate.
 */
@Slf4j
public class ConnectionRateLimiter {

    private static volatile ConnectionRateLimiter sharedInstance;

    private final boolean enabled;
    private final int maxConnections;
    private final int maxConnectionsPerIp;
    private final int connectRatePerSecond;
    private final Set<String> trustedProxies;

    // Track total active connections across all verticles
    private final AtomicInteger totalConnections = new AtomicInteger(0);

    // Track connections per IP
    private final ConcurrentHashMap<String, Integer> connectionsPerIp = new ConcurrentHashMap<>();

    // Track connection rate
    private final AtomicLong connectionCount = new AtomicLong(0);
    private final AtomicLong lastResetTime = new AtomicLong(System.currentTimeMillis());

    /**
     * Get or create the process-wide shared ConnectionRateLimiter instance.
     */
    public static ConnectionRateLimiter getSharedInstance(AppConfig config) {
        ConnectionRateLimiter instance = sharedInstance;
        if (instance == null) {
            synchronized (ConnectionRateLimiter.class) {
                instance = sharedInstance;
                if (instance == null) {
                    instance = new ConnectionRateLimiter(config);
                    sharedInstance = instance;
                }
            }
        }
        return instance;
    }

    /**
     * Reset the shared singleton instance (primarily for testing).
     */
    public static void resetSharedInstance() {
        synchronized (ConnectionRateLimiter.class) {
            sharedInstance = null;
        }
    }

    public ConnectionRateLimiter(AppConfig config) {
        this.enabled = config.isRateLimitEnabled();
        this.maxConnections = config.getMaxConnections();
        this.maxConnectionsPerIp = config.getMaxConnectionsPerIp();
        this.connectRatePerSecond = config.getConnectRatePerSecond();
        this.trustedProxies = normalizeTrustedProxies(config.getTrustedProxies());

        if (enabled) {
            log.info("Connection rate limiting enabled: maxConnections={}, maxPerIp={}, ratePerSec={}, trustedProxies={}",
                    maxConnections, maxConnectionsPerIp, connectRatePerSecond, trustedProxies.size());
        } else {
            log.info("Connection rate limiting disabled; enforcing maxConnections={}", maxConnections);
        }
    }

    private Set<String> normalizeTrustedProxies(List<String> proxies) {
        if (proxies == null || proxies.isEmpty()) {
            return Collections.emptySet();
        }
        Set<String> normalized = new HashSet<>();
        for (String proxy : proxies) {
            if (proxy != null && !proxy.isBlank()) {
                normalized.add(extractIp(proxy.trim()));
            }
        }
        return Collections.unmodifiableSet(normalized);
    }

    /**
     * Check if a new connection should be allowed
     * 
     * @param remoteAddress Client IP address
     * @return true if connection is allowed, false if rate limited
     */
    public boolean allowConnection(String remoteAddress) {
        // Enforce global max-connections across all verticles
        int currentTotal = totalConnections.incrementAndGet();
        if (maxConnections > 0 && currentTotal > maxConnections) {
            totalConnections.decrementAndGet();
            log.warn("Connection limit: max connections ({}) exceeded", maxConnections);
            return false;
        }

        if (!enabled) {
            return true;
        }

        // Extract IP from address
        String ip = extractIp(remoteAddress);
        boolean isTrustedProxy = trustedProxies.contains(ip);

        // Track per-IP limit using atomic compute to avoid race conditions (skip for trusted proxies)
        if (!isTrustedProxy) {
            int ipCount = connectionsPerIp.compute(ip, (k, v) -> v == null ? 1 : v + 1);
            if (maxConnectionsPerIp > 0 && ipCount > maxConnectionsPerIp) {
                log.warn("Rate limit: IP {} exceeded max connections ({})", ip, maxConnectionsPerIp);
                // Revert both per-IP and total increments
                connectionsPerIp.computeIfPresent(ip, (k, v) -> v <= 1 ? null : v - 1);
                totalConnections.decrementAndGet();
                return false;
            }
        }

        // Check overall rate limit with fixed race condition
        long now = System.currentTimeMillis();
        long expected = lastResetTime.get();

        if (now - expected >= 1000) {
            // Use CAS with the captured expected value to avoid race condition
            if (lastResetTime.compareAndSet(expected, now)) {
                connectionCount.set(0);
            }
        }

        long currentRate = connectionCount.incrementAndGet();
        if (connectRatePerSecond > 0 && currentRate > connectRatePerSecond) {
            connectionCount.decrementAndGet();
            log.warn("Rate limit: Connection rate exceeded ({}/sec)", connectRatePerSecond);
            // Revert IP increment (if tracked) and total counter
            if (!isTrustedProxy) {
                connectionsPerIp.computeIfPresent(ip, (k, v) -> v <= 1 ? null : v - 1);
            }
            totalConnections.decrementAndGet();
            return false;
        }

        // Allow connection
        return true;
    }

    /**
     * Called when a connection is closed
     */
    public void connectionClosed(String remoteAddress) {
        totalConnections.updateAndGet(v -> v > 0 ? v - 1 : 0);

        if (!enabled) {
            return;
        }

        String ip = extractIp(remoteAddress);
        if (!trustedProxies.contains(ip)) {
            connectionsPerIp.computeIfPresent(ip, (k, v) -> v <= 1 ? null : v - 1);
        }
    }

    private String extractIp(String remoteAddress) {
        if (remoteAddress == null) {
            return "unknown";
        }

        int start = 0;
        int len = remoteAddress.length();
        if (len > 0 && remoteAddress.charAt(0) == '/') {
            start = 1;
        }

        int colonIndex = remoteAddress.lastIndexOf(':');
        int end = (colonIndex > start) ? colonIndex : len;

        if (start == 0 && end == len) {
            return remoteAddress;
        }
        return remoteAddress.substring(start, end);
    }

    /**
     * Get current connection count for an IP
     */
    public int getConnectionCount(String ip) {
        Integer count = connectionsPerIp.get(extractIp(ip));
        return count != null ? count : 0;
    }

    /**
     * Get total active connections across all verticles
     */
    public int getTotalConnections() {
        return totalConnections.get();
    }

    /**
     * Get total tracked IPs
     */
    public int getTrackedIpCount() {
        return connectionsPerIp.size();
    }
}
