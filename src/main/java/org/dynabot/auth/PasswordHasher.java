package org.dynabot.auth;

import at.favre.lib.crypto.bcrypt.BCrypt;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Utility for BCrypt password hashing and constant-time credential verification.
 */
public class PasswordHasher {

    public static final int DEFAULT_COST = 12;
    public static final int MIN_COST = 4;
    public static final int MAX_COST = 31;

    private final int cost;
    private final String dummyHash;

    public PasswordHasher() {
        this(DEFAULT_COST);
    }

    public PasswordHasher(int cost) {
        if (cost < MIN_COST || cost > MAX_COST) {
            throw new IllegalArgumentException(
                    "BCrypt cost must be between " + MIN_COST + " and " + MAX_COST + ", got: " + cost);
        }
        this.cost = cost;
        this.dummyHash = BCrypt.withDefaults().hashToString(cost, "dynamq-dummy-password".toCharArray());
    }

    public int getCost() {
        return cost;
    }

    /**
     * Hash a plaintext password with BCrypt.
     */
    public String hash(String plaintext) {
        if (plaintext == null) {
            throw new IllegalArgumentException("Password must not be null");
        }
        return BCrypt.withDefaults().hashToString(cost, plaintext.toCharArray());
    }

    /**
     * Hash the value if it is not already a valid BCrypt hash.
     */
    public String hashIfNeeded(String passwordOrHash) {
        if (passwordOrHash == null) {
            throw new IllegalArgumentException("Password must not be null");
        }
        if (isBcryptHash(passwordOrHash)) {
            return passwordOrHash;
        }
        return hash(passwordOrHash);
    }

    /**
     * Verify a plaintext password against a BCrypt hash in constant time.
     */
    public boolean verify(String plaintext, String bcryptHash) {
        if (plaintext == null || bcryptHash == null || !isBcryptHash(bcryptHash)) {
            return false;
        }
        BCrypt.Result result = BCrypt.verifyer().verify(plaintext.toCharArray(), bcryptHash);
        return result.verified;
    }

    /**
     * Perform a dummy BCrypt verification to equalize timing when a user does not exist.
     */
    public void dummyVerify(String plaintext) {
        String candidate = plaintext != null ? plaintext : "";
        BCrypt.verifyer().verify(candidate.toCharArray(), dummyHash);
    }

    /**
     * Check whether a string looks like a valid BCrypt hash ($2a$, $2b$, or $2y$, 60 chars).
     */
    public static boolean isBcryptHash(String value) {
        if (value == null || value.length() != 60) {
            return false;
        }
        return value.startsWith("$2a$") || value.startsWith("$2b$") || value.startsWith("$2y$");
    }

    /**
     * Constant-time string comparison over UTF-8 bytes (used only when legacy plaintext migration is enabled).
     */
    public static boolean constantTimeEquals(String expected, String actual) {
        if (expected == null || actual == null) {
            return false;
        }
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                actual.getBytes(StandardCharsets.UTF_8));
    }
}
