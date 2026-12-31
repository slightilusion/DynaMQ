package org.dynabot.admin;

import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.net.SocketAddress;
import io.vertx.ext.web.RoutingContext;

import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Resolves the effective client IP address for Admin HTTP rate limiting and auth lockout.
 * Matches {@link org.dynabot.mqtt.ConnectionRateLimiter} trusted-proxy normalization:
 * forwarding headers ({@code X-Forwarded-For}, {@code X-Real-IP}) are honored only when
 * the direct TCP peer IP is in the configured {@code trusted-proxies} set.
 */
public final class ClientIpResolver {

    private final Set<String> trustedProxies;

    public ClientIpResolver(List<String> configuredTrustedProxies) {
        this.trustedProxies = normalizeTrustedProxies(configuredTrustedProxies);
    }

    public String resolveClientIp(RoutingContext ctx) {
        if (ctx == null || ctx.request() == null) {
            return "unknown";
        }
        return resolveClientIp(ctx.request());
    }

    public String resolveClientIp(HttpServerRequest request) {
        if (request == null) {
            return "unknown";
        }
        SocketAddress remote = request.remoteAddress();
        String directIp = extractIp(remote != null ? remote.hostAddress() : null);
        if ("unknown".equals(directIp) && remote != null) {
            directIp = extractIp(remote.host());
        }

        if (!trustedProxies.contains(directIp)) {
            return directIp;
        }

        String xff = request.getHeader("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) {
            String[] parts = xff.split(",");
            // Walk right-to-left to find the first untrusted client IP behind trusted proxies
            String leftmostValid = null;
            for (int i = parts.length - 1; i >= 0; i--) {
                String candidate = extractIp(parts[i].trim());
                if (!candidate.isEmpty() && !"unknown".equals(candidate)) {
                    leftmostValid = candidate;
                    if (!trustedProxies.contains(candidate)) {
                        return candidate;
                    }
                }
            }
            if (leftmostValid != null) {
                return leftmostValid;
            }
        }

        String realIp = request.getHeader("X-Real-IP");
        if (realIp != null && !realIp.isBlank()) {
            String candidate = extractIp(realIp.trim());
            if (!candidate.isEmpty() && !"unknown".equals(candidate)) {
                return candidate;
            }
        }

        return directIp;
    }

    static Set<String> normalizeTrustedProxies(List<String> proxies) {
        if (proxies == null || proxies.isEmpty()) {
            return Collections.emptySet();
        }
        Set<String> normalized = new HashSet<>();
        for (String proxy : proxies) {
            if (proxy != null && !proxy.isBlank()) {
                String extracted = extractIp(proxy.trim());
                if (!extracted.isEmpty() && !"unknown".equals(extracted)) {
                    normalized.add(extracted);
                }
            }
        }
        return Collections.unmodifiableSet(normalized);
    }

    static String extractIp(String remoteAddress) {
        if (remoteAddress == null || remoteAddress.isBlank()) {
            return "unknown";
        }
        String trimmed = remoteAddress.trim();
        int start = (!trimmed.isEmpty() && trimmed.charAt(0) == '/') ? 1 : 0;
        String value = start > 0 ? trimmed.substring(start) : trimmed;

        // Bracketed IPv6 e.g. [::1]:8080 or [::1]
        if (value.startsWith("[")) {
            int closeBracket = value.indexOf(']');
            if (closeBracket > 1) {
                return value.substring(1, closeBracket);
            }
        }

        // Only strip trailing :port if there is a single colon (IPv4:port), preserving raw IPv6 addresses
        int firstColon = value.indexOf(':');
        int lastColon = value.lastIndexOf(':');
        if (firstColon > 0 && firstColon == lastColon) {
            return value.substring(0, firstColon);
        }
        return value;
    }
}
