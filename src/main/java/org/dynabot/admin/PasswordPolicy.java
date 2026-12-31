package org.dynabot.admin;

import org.dynabot.config.AppConfig;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Configurable password policy validator for MQTT user provisioning.
 * Validation error messages describe unmet rules without ever echoing the candidate password.
 */
public final class PasswordPolicy {

    private final int minLength;
    private final int maxLength;
    private final boolean requireUppercase;
    private final boolean requireLowercase;
    private final boolean requireDigit;
    private final boolean requireSpecial;

    public PasswordPolicy(AppConfig config) {
        this(
                config.getPasswordMinLength(),
                config.getPasswordMaxLength(),
                config.isPasswordRequireUppercase(),
                config.isPasswordRequireLowercase(),
                config.isPasswordRequireDigit(),
                config.isPasswordRequireSpecial());
    }

    public PasswordPolicy(int minLength, int maxLength,
            boolean requireUppercase, boolean requireLowercase,
            boolean requireDigit, boolean requireSpecial) {
        this.minLength = Math.max(1, minLength);
        this.maxLength = Math.max(this.minLength, maxLength);
        this.requireUppercase = requireUppercase;
        this.requireLowercase = requireLowercase;
        this.requireDigit = requireDigit;
        this.requireSpecial = requireSpecial;
    }

    /**
     * Validate a candidate password.
     *
     * @param password candidate password
     * @return {@link Optional#empty()} if compliant, or a sanitized policy violation message
     */
    public Optional<String> validate(String password) {
        if (password == null || password.isEmpty()) {
            return Optional.of("password is required and must be a non-empty string");
        }

        List<String> violations = new ArrayList<>();
        if (password.length() < minLength) {
            violations.add("be at least " + minLength + " characters long");
        }
        if (password.length() > maxLength) {
            violations.add("be at most " + maxLength + " characters long");
        }

        boolean hasUpper = false;
        boolean hasLower = false;
        boolean hasDigit = false;
        boolean hasSpecial = false;

        for (int i = 0; i < password.length(); i++) {
            char ch = password.charAt(i);
            if (Character.isUpperCase(ch)) {
                hasUpper = true;
            } else if (Character.isLowerCase(ch)) {
                hasLower = true;
            } else if (Character.isDigit(ch)) {
                hasDigit = true;
            } else if (!Character.isWhitespace(ch)) {
                hasSpecial = true;
            }
        }

        if (requireUppercase && !hasUpper) {
            violations.add("include at least one uppercase letter");
        }
        if (requireLowercase && !hasLower) {
            violations.add("include at least one lowercase letter");
        }
        if (requireDigit && !hasDigit) {
            violations.add("include at least one digit");
        }
        if (requireSpecial && !hasSpecial) {
            violations.add("include at least one special character");
        }

        if (violations.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of("Password does not meet policy requirements: must " + String.join(", ", violations));
    }
}
