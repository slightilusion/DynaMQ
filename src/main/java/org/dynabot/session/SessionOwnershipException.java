package org.dynabot.session;

/**
 * Thrown when a client attempts to connect, restore, or clear a session
 * belonging to a different authenticated user (or an unowned legacy session
 * while authentication is enabled).
 */
public class SessionOwnershipException extends RuntimeException {

    private final String clientId;
    private final String requestingUsername;

    public SessionOwnershipException(String clientId, String requestingUsername, String message) {
        super(message);
        this.clientId = clientId;
        this.requestingUsername = requestingUsername;
    }

    public String getClientId() {
        return clientId;
    }

    public String getRequestingUsername() {
        return requestingUsername;
    }
}
