package org.dynabot.config;

import java.util.Locale;

/**
 * Role assigned to an Admin API key for Role-Based Access Control (RBAC).
 */
public enum AdminRole {
    /**
     * Full access to all Admin API endpoints (read and write).
     */
    ADMIN,

    /**
     * Read-only access to GET, HEAD, and OPTIONS Admin API endpoints.
     */
    VIEWER;

    /**
     * Parse a role name case-insensitively.
     *
     * @param value role name (e.g., "ADMIN" or "VIEWER")
     * @return matching {@link AdminRole}
     * @throws IllegalArgumentException if the role is null, blank, or unrecognized
     */
    public static AdminRole fromString(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Admin role must not be blank");
        }
        try {
            return AdminRole.valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(
                    "Invalid admin role '" + value + "'. Allowed values: ADMIN, VIEWER", e);
        }
    }
}
