package org.dynabot.mqtt;

import io.vertx.core.json.JsonObject;
import org.dynabot.config.AppConfig;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ConnectionRateLimiterTest {

    @Test
    void allowsAllWhenDisabled() {
        JsonObject raw = new JsonObject().put("dynamq", new JsonObject()
                .put("admin", new JsonObject()
                        .put("rate-limit", new JsonObject()
                                .put("enabled", false)
                                .put("max-connections-per-ip", 1)
                                .put("connect-rate-per-second", 1))));

        ConnectionRateLimiter limiter = new ConnectionRateLimiter(new AppConfig(raw));
        assertTrue(limiter.allowConnection("/127.0.0.1:10001"));
        assertTrue(limiter.allowConnection("/127.0.0.1:10002"));
        assertEquals(0, limiter.getTrackedIpCount());
    }

    @Test
    void enforcesPerIpLimitAndReleasesOnClose() {
        JsonObject raw = new JsonObject().put("dynamq", new JsonObject()
                .put("admin", new JsonObject()
                        .put("rate-limit", new JsonObject()
                                .put("enabled", true)
                                .put("max-connections-per-ip", 2)
                                .put("connect-rate-per-second", 100))));

        ConnectionRateLimiter limiter = new ConnectionRateLimiter(new AppConfig(raw));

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
        JsonObject raw = new JsonObject().put("dynamq", new JsonObject()
                .put("admin", new JsonObject()
                        .put("rate-limit", new JsonObject()
                                .put("enabled", true)
                                .put("max-connections-per-ip", 10)
                                .put("connect-rate-per-second", 2))));

        ConnectionRateLimiter limiter = new ConnectionRateLimiter(new AppConfig(raw));

        assertTrue(limiter.allowConnection("10.0.0.1:1883"));
        assertTrue(limiter.allowConnection(null));
        assertFalse(limiter.allowConnection("10.0.0.2:1883"));
        assertEquals(0, limiter.getConnectionCount("10.0.0.2"));
        assertEquals(1, limiter.getConnectionCount("unknown"));
    }
}
