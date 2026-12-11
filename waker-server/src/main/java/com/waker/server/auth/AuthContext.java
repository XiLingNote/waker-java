package com.waker.server.auth;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;

/**
 * Request-scoped holder for the authenticated user principal.
 */
public final class AuthContext {

    private static final ThreadLocal<AuthenticatedUser> CURRENT = new ThreadLocal<>();

    private AuthContext() {}

    public static void set(AuthenticatedUser user) {
        if (user == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(user);
        }
    }

    public static AuthenticatedUser current() {
        return CURRENT.get();
    }

    public static AuthenticatedUser requireCurrent() {
        AuthenticatedUser user = CURRENT.get();
        if (user == null) {
            throw new WakerException(ErrorCode.UNAUTHORIZED, "Authentication required");
        }
        return user;
    }

    public static AuthenticatedUser requireCurrentUser() {
        return requireCurrent();
    }

    public static void clear() {
        CURRENT.remove();
    }
}
