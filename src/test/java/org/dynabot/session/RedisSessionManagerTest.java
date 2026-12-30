package org.dynabot.session;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class RedisSessionManagerTest {

    @Test
    void redactsPasswordWithEmptyUsername() {
        String sanitized = RedisSessionManager.sanitizeRedisUri("redis://:supersecret@host.docker.internal:6379");
        assertEquals("redis://host.docker.internal:6379", sanitized);
        assertFalse(sanitized.contains("supersecret"));
    }

    @Test
    void redactsUsernamePasswordPathAndQuery() {
        String sanitized = RedisSessionManager.sanitizeRedisUri("redis://admin:p4ssw0rd@redis.internal:6379/2?timeout=5");
        assertEquals("redis://redis.internal:6379", sanitized);
        assertFalse(sanitized.contains("admin"));
        assertFalse(sanitized.contains("p4ssw0rd"));
    }

    @Test
    void preservesRedissTlsSchemeAndPort() {
        String sanitized = RedisSessionManager.sanitizeRedisUri("rediss://user:secret@redis.prod.local:6380");
        assertEquals("rediss://redis.prod.local:6380", sanitized);
        assertFalse(sanitized.contains("secret"));
    }

    @Test
    void preservesUriWithoutUserinfo() {
        assertEquals("redis://localhost:6379",
                RedisSessionManager.sanitizeRedisUri("redis://localhost:6379"));
    }

    @Test
    void handlesUriWithoutExplicitPort() {
        assertEquals("redis://redis.internal",
                RedisSessionManager.sanitizeRedisUri("redis://:secret@redis.internal"));
    }

    @Test
    void redactsPasswordContainingAtSign() {
        String sanitized = RedisSessionManager.sanitizeRedisUri("redis://:p@ssw@rd@redis.internal:6379/0");
        assertEquals("redis://redis.internal:6379", sanitized);
        assertFalse(sanitized.contains("p@ss"));
    }

    @Test
    void handlesIpv6Host() {
        assertEquals("redis://[::1]:6379",
                RedisSessionManager.sanitizeRedisUri("redis://:secret@[::1]:6379"));
    }

    @Test
    void handlesMalformedStringWithoutThrowingOrLeaking() {
        String sanitized = RedisSessionManager.sanitizeRedisUri("not a valid uri secret123");
        assertEquals("<redacted>", sanitized);
        assertFalse(sanitized.contains("secret123"));
    }

    @Test
    void handlesNullAndBlankStrings() {
        assertEquals("<unconfigured>", RedisSessionManager.sanitizeRedisUri(null));
        assertEquals("<unconfigured>", RedisSessionManager.sanitizeRedisUri("   "));
    }
}
