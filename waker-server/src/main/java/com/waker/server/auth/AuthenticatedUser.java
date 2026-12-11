package com.waker.server.auth;

import java.util.List;

/**
 * Immutable authenticated principal attached to the current request context.
 */
public record AuthenticatedUser(String userId, String username, String role, String authType, List<String> scopes) {

    public AuthenticatedUser {
        scopes = scopes == null ? List.of() : List.copyOf(scopes);
    }

    public boolean isAdmin() {
        return "admin".equalsIgnoreCase(role);
    }
}
