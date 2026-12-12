package com.waker.server.auth;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Admin-only user management endpoints for listing accounts and disabling/enabling users.
 */
@RestController
@RequestMapping({"/api/admin/users", "/api/v1/admin/users"})
public final class AdminUsersController {

    private final AuthService authService;

    public AdminUsersController(AuthService authService) {
        this.authService = Objects.requireNonNull(authService, "authService must not be null");
    }

    @GetMapping
    public Map<String, Object> listUsers() {
        AuthenticatedUser current = AuthContext.requireCurrent();
        List<AdminUserResponse> users = authService.listAllUsers(current).stream()
                .map(AdminUserResponse::from)
                .toList();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("users", users);
        body.put("items", users);
        body.put("total", users.size());
        return body;
    }

    @PostMapping("/{userId}/disable")
    public AdminUserResponse disableUser(@PathVariable("userId") String userId) {
        AuthenticatedUser current = AuthContext.requireCurrent();
        return AdminUserResponse.from(authService.setUserActive(current, userId, false));
    }

    @PostMapping("/{userId}/enable")
    public AdminUserResponse enableUser(@PathVariable("userId") String userId) {
        AuthenticatedUser current = AuthContext.requireCurrent();
        return AdminUserResponse.from(authService.setUserActive(current, userId, true));
    }

    public record AdminUserResponse(
            String id,
            String username,
            String email,
            String role,
            @JsonProperty("system_role") String systemRole,
            @JsonProperty("is_active") boolean active,
            boolean disabled,
            @JsonProperty("created_at") Instant createdAt) {

        static AdminUserResponse from(AuthService.UserProfile profile) {
            String effectiveEmail =
                    (profile.email() == null || profile.email().isBlank()) ? profile.username() : profile.email();
            return new AdminUserResponse(
                    profile.id(),
                    profile.username(),
                    effectiveEmail,
                    profile.role(),
                    profile.role(),
                    profile.active(),
                    !profile.active(),
                    profile.createdAt());
        }
    }
}
