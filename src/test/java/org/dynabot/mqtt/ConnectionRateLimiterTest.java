package org.dynabot.mqtt;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.dynabot.config.AppConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class ConnectionRateLimiterTest {

    @BeforeEach
    @AfterEach
    void resetSingleton() {
        ConnectionRateLimiter.resetSharedInstance();
    }

    private AppConfig buildConfig(int maxConnections, boolean rateLimitEnabled,
            int maxPerIp, int ratePerSec, Object trustedProxies, Boolean proxyProtocolEnabled) {
        JsonObject server = new JsonObject()
                .put("max-connections", maxConnections);
        if (proxyProtocolEnabled != null) {
            server.put("proxy-protocol-enabled", proxyProtocolEnabled);
        }

        JsonObject rateLimit = new JsonObject()
                .put("enabled", rateLimitEnabled)
                .put("max-connections-per-ip", maxPerIp)
                .put("connect-rate-per-second", ratePerSec);
        if (trustedProxies != null) {
            rateLimit.put("trusted-proxies", trustedProxies);
        }

        JsonObject root = new JsonObject()
                .put("dynamq", new JsonObject()
                        .put("server", server)
                        .put("admin", new JsonObject()
                                .put("auth", new JsonObject().put("api-key", "test-admin-key-0123456789abcdef0123"))
                                .put("rate-limit", rateLimit)));
        return new AppConfig(root);
    }

    @Test
    void sharedSingletonReturnsSameInstanceAcrossThreads() throws Exception {
        AppConfig config = buildConfig(10, true, 5, 100, null, null);
        int threads = 8;
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        Set<ConnectionRateLimiter> instances = ConcurrentHashMap.newKeySet();

        for (int i = 0; i < threads; i++) {
            executor.submit(() -> {
                ready.countDown();
                try {
                    start.await();
                    instances.add(ConnectionRateLimiter.getSharedInstance(config));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }

        assertTrue(ready.await(5, TimeUnit.SECONDS));
        start.countDown();
        assertTrue(done.await(5, TimeUnit.SECONDS));
        executor.shutdownNow();

        assertEquals(1, instances.size(), "All callers should share one ConnectionRateLimiter instance");
    }

    @Test
    void enforcesGlobalMaxConnectionsAndRevertsOnFailure() {
        AppConfig config = buildConfig(2, true, 10, 100, null, null);
        ConnectionRateLimiter limiter = new ConnectionRateLimiter(config);

        assertTrue(limiter.allowConnection("10.0.0.1:1001"));
        assertTrue(limiter.allowConnection("10.0.0.2:1002"));
        assertEquals(2, limiter.getTotalConnections());

        // 3rd connection from a different IP exceeds global max-connections
        assertFalse(limiter.allowConnection("10.0.0.3:1003"));
        assertEquals(2, limiter.getTotalConnections());
        assertEquals(0, limiter.getConnectionCount("10.0.0.3"));

        // Closing one connection frees a global slot
        limiter.connectionClosed("10.0.0.1:1001");
        assertEquals(1, limiter.getTotalConnections());
        assertEquals(0, limiter.getConnectionCount("10.0.0.1"));
        assertTrue(limiter.allowConnection("10.0.0.3:1003"));
        assertEquals(2, limiter.getTotalConnections());
    }

    @Test
    void enforcesGlobalMaxConnectionsEvenWhenRateLimitDisabled() {
        AppConfig config = buildConfig(2, false, 1, 1, null, null);
        ConnectionRateLimiter limiter = new ConnectionRateLimiter(config);

        assertTrue(limiter.allowConnection("10.0.0.1:1001"));
        assertTrue(limiter.allowConnection("10.0.0.1:1002"));
        assertFalse(limiter.allowConnection("10.0.0.1:1003"));
        assertEquals(2, limiter.getTotalConnections());

        limiter.connectionClosed("10.0.0.1:1001");
        assertEquals(1, limiter.getTotalConnections());
        assertTrue(limiter.allowConnection("10.0.0.1:1003"));
    }

    @Test
    void revertsTotalAndPerIpCountersWhenPerIpOrRateLimitExceeded() {
        // Test per-IP limit revert
        AppConfig perIpConfig = buildConfig(10, true, 1, 100, null, null);
        ConnectionRateLimiter perIpLimiter = new ConnectionRateLimiter(perIpConfig);

        assertTrue(perIpLimiter.allowConnection("/192.168.1.10:5000"));
        assertFalse(perIpLimiter.allowConnection("/192.168.1.10:5001"));
        assertEquals(1, perIpLimiter.getTotalConnections());
        assertEquals(1, perIpLimiter.getConnectionCount("192.168.1.10"));

        // Test connect-rate-per-second revert
        AppConfig rateConfig = buildConfig(10, true, 10, 2, null, null);
        ConnectionRateLimiter rateLimiter = new ConnectionRateLimiter(rateConfig);

        assertTrue(rateLimiter.allowConnection("192.168.1.1:5000"));
        assertTrue(rateLimiter.allowConnection("192.168.1.2:5001"));
        assertFalse(rateLimiter.allowConnection("192.168.1.3:5002"));
        assertEquals(2, rateLimiter.getTotalConnections());
        assertEquals(0, rateLimiter.getConnectionCount("192.168.1.3"));
        assertEquals(2, rateLimiter.getTrackedIpCount());
    }

    @Test
    void trustedProxySkipsPerIpLimitButEnforcesGlobalMaxAndRateLimit() {
        AppConfig config = buildConfig(3, true, 1, 4, new JsonArray().add("172.18.0.5"), null);
        ConnectionRateLimiter limiter = new ConnectionRateLimiter(config);

        // Trusted proxy can open more than maxPerIp (1) connections
        assertTrue(limiter.allowConnection("/172.18.0.5:40001"));
        assertTrue(limiter.allowConnection("172.18.0.5:40002"));
        assertTrue(limiter.allowConnection("172.18.0.5:40003"));
        assertEquals(3, limiter.getTotalConnections());
        assertEquals(0, limiter.getConnectionCount("172.18.0.5"));
        assertEquals(0, limiter.getTrackedIpCount());

        // Still blocked by global max-connections (3)
        assertFalse(limiter.allowConnection("172.18.0.5:40004"));
        assertEquals(3, limiter.getTotalConnections());

        // Closing connections decrements totalConnections
        limiter.connectionClosed("172.18.0.5:40001");
        limiter.connectionClosed("172.18.0.5:40002");
        assertEquals(1, limiter.getTotalConnections());

        // 4th connection in the same second is allowed (connect-rate-per-second = 4)
        assertTrue(limiter.allowConnection("172.18.0.5:40005"));
        assertEquals(2, limiter.getTotalConnections());

        // 5th connection in the same second is blocked by connect-rate-per-second (4)
        assertFalse(limiter.allowConnection("172.18.0.5:40006"));
        assertEquals(2, limiter.getTotalConnections());
    }

    @Test
    void appConfigParsesProxyProtocolAndTrustedProxies() {
        AppConfig defaults = new AppConfig(new JsonObject().put("dynamq", new JsonObject()
                .put("admin", new JsonObject()
                        .put("auth", new JsonObject().put("api-key", "test-admin-key-0123456789abcdef0123")))));
        assertFalse(defaults.isProxyProtocolEnabled());
        assertTrue(defaults.getTrustedProxies().isEmpty());

        AppConfig withArray = buildConfig(100, true, 10, 50,
                new JsonArray().add(" 10.0.0.1 ").add("10.0.0.2"), true);
        assertTrue(withArray.isProxyProtocolEnabled());
        assertEquals(List.of("10.0.0.1", "10.0.0.2"), withArray.getTrustedProxies());

        AppConfig withCsv = buildConfig(100, true, 10, 50, "10.0.0.3, 10.0.0.4 ", false);
        assertFalse(withCsv.isProxyProtocolEnabled());
        assertEquals(List.of("10.0.0.3", "10.0.0.4"), withCsv.getTrustedProxies());
    }

    @Test
    void allowsAllWhenDisabled() {
        AppConfig config = buildConfig(150000, false, 1, 1, null, null);
        ConnectionRateLimiter limiter = new ConnectionRateLimiter(config);

        assertTrue(limiter.allowConnection("/127.0.0.1:10001"));
        assertTrue(limiter.allowConnection("/127.0.0.1:10002"));
        assertEquals(0, limiter.getTrackedIpCount());
    }

    @Test
    void enforcesPerIpLimitAndReleasesOnClose() {
        AppConfig config = buildConfig(150000, true, 2, 100, null, null);
        ConnectionRateLimiter limiter = new ConnectionRateLimiter(config);

        assertTrue(limiter.allowConnection("/192.168.1.10:50001"));
        assertTrue(limiter.allowConnection("/192.168.1.10:50002"));
        assertFalse(limiter.allowConnection("/192.168.1.10:50003"));
        assertEquals(2, limiter.getConnectionCount("192.168.1.10"));
        assertEquals(1, limiter.getTrackedIpCount());

        limiter.connectionClosed("/192.168.1.10:50001");
        assertEquals(1, limiter.getConnectionCount("192.168.1.10"));
        assertTrue(limiter.allowConnection("/192.168.1.10:50004"));

        limiter.connectionClosed("/192.168.1.10:50002");
        limiter.connectionClosed("/192.168.1.10:50004");
        assertEquals(0, limiter.getConnectionCount("192.168.1.10"));
        assertEquals(0, limiter.getTrackedIpCount());
    }

    @Test
    void enforcesGlobalConnectRatePerSecondAndHandlesNullAddress() {
        AppConfig config = buildConfig(150000, true, 10, 2, null, null);
        ConnectionRateLimiter limiter = new ConnectionRateLimiter(config);

        assertTrue(limiter.allowConnection("10.0.0.1:1883"));
        assertTrue(limiter.allowConnection(null));
        assertFalse(limiter.allowConnection("10.0.0.2:1883"));
        assertEquals(0, limiter.getConnectionCount("10.0.0.2"));
        assertEquals(1, limiter.getConnectionCount("unknown"));
    }
}
