package org.dynabot.config;

import java.util.Objects;

/**
 * Represents a scoped Admin API key with a non-secret identifier and role.
 * {@link #toString()} intentionally redacts the raw key secret.
 */
public record AdminApiKey(String name, String key, AdminRole role) {

    public AdminApiKey {
        Objects.requireNonNull(name, "API key name must not be null");
        Objects.requireNonNull(key, "API key value must not be null");
        Objects.requireNonNull(role, "API key role must not be null");
        if (name.isBlank()) {
            throw new IllegalArgumentException("API key name must not be blank");
        }
        if (key.isBlank()) {
            throw new IllegalArgumentException("API key value must not be blank");
        }
    }

    @Override
    public String toString() {
        return "AdminApiKey[name=" + name + ", role=" + role + ", key=***]";
    }
}
