package com.waker.server.auth;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST endpoints for system initialization, local login, session management, and PAT lifecycle.
 */
@RestController
@RequestMapping({"/api/auth", "/api/v1/auth"})
public final class AuthController {

    public static final String ACCESS_COOKIE_NAME = "waker_access_token";
    public static final String FRONTEND_ACCESS_COOKIE_NAME = "access_token";

    private static final Set<String> ALLOWED_PREFERENCE_KEYS =
            Set.of("notification_enabled", "model_name", "mode", "reasoning_effort", "locale");

    private final AuthService authService;
    private final AuthProperties authProperties;
    private final Map<String, Map<String, Object>> userPreferences = new ConcurrentHashMap<>();

    public AuthController(AuthService authService, AuthProperties authProperties) {
        this.authService = Objects.requireNonNull(authService, "authService must not be null");
        this.authProperties = Objects.requireNonNull(authProperties, "authProperties must not be null");
    }

    @GetMapping("/setup-status")
    public SetupStatusResponse setupStatus() {
        AuthService.SetupStatus status = authService.setupStatus();
        return new SetupStatusResponse(
                status.initialized(), status.allowRegistration(), !status.initialized(), status.allowRegistration());
    }

    @GetMapping("/providers")
    public Map<String, Object> providers() {
        return Map.of("providers", List.of());
    }

    @PostMapping("/initialize")
    public AuthSessionResponse initialize(@RequestBody InitializeRequest request, HttpServletResponse response) {
        String username =
                (request.username() == null || request.username().isBlank()) ? request.email() : request.username();
        AuthService.AuthSession session = authService.initializeAdmin(username, request.email(), request.password());
        writeAuthCookie(response, session.accessToken());
        return AuthSessionResponse.from(session);
    }

    @PostMapping(value = "/login/local", consumes = MediaType.APPLICATION_JSON_VALUE)
    public AuthSessionResponse loginLocal(
            @RequestBody LoginRequest request, HttpServletRequest httpRequest, HttpServletResponse response) {
        String clientIp = extractClientIp(httpRequest);
        AuthService.AuthSession session = authService.loginLocal(request.username(), request.password(), clientIp);
        writeAuthCookie(response, session.accessToken());
        return AuthSessionResponse.from(session);
    }

    @PostMapping(value = "/login/local", consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE)
    public AuthSessionResponse loginLocalForm(
            @RequestParam("username") String username,
            @RequestParam("password") String password,
            HttpServletRequest httpRequest,
            HttpServletResponse response) {
        String clientIp = extractClientIp(httpRequest);
        AuthService.AuthSession session = authService.loginLocal(username, password, clientIp);
        writeAuthCookie(response, session.accessToken());
        return AuthSessionResponse.from(session);
    }

    @PostMapping("/register")
    public AuthSessionResponse register(@RequestBody InitializeRequest request, HttpServletResponse response) {
        String username =
                (request.username() == null || request.username().isBlank()) ? request.email() : request.username();
        AuthService.AuthSession session = authService.register(username, request.email(), request.password());
        writeAuthCookie(response, session.accessToken());
        return AuthSessionResponse.from(session);
    }

    @GetMapping("/me")
    public UserResponse me() {
        AuthenticatedUser current = AuthContext.requireCurrent();
        return UserResponse.from(authService.getCurrentUser(current.userId()));
    }

    @GetMapping("/preferences")
    public Map<String, Object> getPreferences(
            @RequestHeader(value = "X-Expected-User-Id", required = false) String expectedUserId) {
        AuthenticatedUser current = requireMatchingPreferenceOwner(expectedUserId);
        Map<String, Object> stored = userPreferences.getOrDefault(current.userId(), Map.of());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("notification_enabled", stored.get("notification_enabled"));
        result.put("model_name", stored.get("model_name"));
        result.put("mode", stored.get("mode"));
        result.put("reasoning_effort", stored.get("reasoning_effort"));
        result.put("locale", stored.get("locale"));
        return result;
    }

    @PatchMapping("/preferences")
    public ResponseEntity<Void> patchPreferences(
            @RequestBody(required = false) Map<String, Object> body,
            @RequestHeader(value = "X-Expected-User-Id", required = false) String expectedUserId) {
        AuthenticatedUser current = requireMatchingPreferenceOwner(expectedUserId);
        if (body != null && !body.isEmpty()) {
            userPreferences.compute(current.userId(), (uid, existing) -> {
                Map<String, Object> next = existing == null ? new LinkedHashMap<>() : new LinkedHashMap<>(existing);
                for (Map.Entry<String, Object> entry : body.entrySet()) {
                    if (ALLOWED_PREFERENCE_KEYS.contains(entry.getKey())) {
                        if (entry.getValue() == null) {
                            next.remove(entry.getKey());
                        } else {
                            next.put(entry.getKey(), entry.getValue());
                        }
                    }
                }
                return next;
            });
        }
        return ResponseEntity.noContent().build();
    }

    private AuthenticatedUser requireMatchingPreferenceOwner(String expectedUserId) {
        AuthenticatedUser current = AuthContext.requireCurrent();
        if (expectedUserId != null
                && !expectedUserId.isBlank()
                && !current.userId().equals(expectedUserId.trim())) {
            throw new WakerException(ErrorCode.CONFLICT, "The signed-in account changed; reload this page");
        }
        return current;
    }

    @PostMapping("/logout")
    public Map<String, Object> logout(HttpServletResponse response) {
        AuthenticatedUser current = AuthContext.requireCurrent();
        authService.logout(current.userId());
        clearAuthCookie(response);
        return Map.of("status", "ok");
    }

    @PostMapping("/change-password")
    public AuthSessionResponse changePassword(
            @RequestBody ChangePasswordRequest request, HttpServletResponse response) {
        AuthenticatedUser current = AuthContext.requireCurrent();
        AuthService.AuthSession session =
                authService.changePassword(current.userId(), request.currentPassword(), request.newPassword());
        writeAuthCookie(response, session.accessToken());
        return AuthSessionResponse.from(session);
    }

    @GetMapping("/pats")
    public Map<String, Object> listPats() {
        AuthenticatedUser current = AuthContext.requireCurrent();
        List<PatItemResponse> items = authService.listPats(current.userId()).stream()
                .map(PatItemResponse::from)
                .toList();
        return Map.of("items", items);
    }

    @PostMapping("/pats")
    public CreatePatResponse createPat(@RequestBody CreatePatRequest request) {
        AuthenticatedUser current = AuthContext.requireCurrent();
        AuthService.CreatedPat created =
                authService.createPat(current.userId(), request.name(), request.scopes(), request.expiresInDays());
        return new CreatePatResponse(PatItemResponse.from(created.pat()), created.token());
    }

    @DeleteMapping("/pats/{patId}")
    public Map<String, Object> revokePat(@PathVariable("patId") String patId) {
        AuthenticatedUser current = AuthContext.requireCurrent();
        authService.revokePat(current.userId(), patId);
        return Map.of("status", "revoked", "id", patId);
    }

    private void writeAuthCookie(HttpServletResponse response, String token) {
        for (String name : List.of(ACCESS_COOKIE_NAME, FRONTEND_ACCESS_COOKIE_NAME)) {
            ResponseCookie cookie = ResponseCookie.from(name, token)
                    .httpOnly(true)
                    .sameSite("Lax")
                    .path("/")
                    .maxAge(authProperties.tokenTtlSeconds())
                    .build();
            response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
        }
    }

    private void clearAuthCookie(HttpServletResponse response) {
        for (String name : List.of(ACCESS_COOKIE_NAME, FRONTEND_ACCESS_COOKIE_NAME)) {
            ResponseCookie cookie = ResponseCookie.from(name, "")
                    .httpOnly(true)
                    .sameSite("Lax")
                    .path("/")
                    .maxAge(0)
                    .build();
            response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
        }
    }

    private static String extractClientIp(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            return forwarded.split(",")[0].trim();
        }
        return request.getRemoteAddr();
    }

    public record SetupStatusResponse(
            @JsonProperty("initialized") boolean initialized,
            @JsonProperty("allow_registration") boolean allowRegistration,
            @JsonProperty("needs_setup") boolean needsSetup,
            @JsonProperty("registration_enabled") boolean registrationEnabled) {}

    public record InitializeRequest(String username, String email, String password) {}

    public record LoginRequest(String username, String password) {}

    public record ChangePasswordRequest(
            @JsonProperty("current_password") String currentPassword,
            @JsonProperty("new_password") String newPassword) {}

    public record CreatePatRequest(
            String name, List<String> scopes, @JsonProperty("expires_in_days") Integer expiresInDays) {}

    public record UserResponse(
            String id,
            String username,
            String email,
            String role,
            @JsonProperty("system_role") String systemRole,
            @JsonProperty("needs_setup") boolean needsSetup,
            boolean disabled,
            @JsonProperty("oauth_provider") String oauthProvider,
            @JsonProperty("is_active") boolean active,
            @JsonProperty("created_at") Instant createdAt) {

        static UserResponse from(AuthService.UserProfile profile) {
            String effectiveEmail =
                    (profile.email() == null || profile.email().isBlank()) ? profile.username() : profile.email();
            return new UserResponse(
                    profile.id(),
                    profile.username(),
                    effectiveEmail,
                    profile.role(),
                    profile.role(),
                    false,
                    !profile.active(),
                    null,
                    profile.active(),
                    profile.createdAt());
        }
    }

    public record AuthSessionResponse(
            @JsonProperty("access_token") String accessToken,
            @JsonProperty("token_type") String tokenType,
            UserResponse user) {

        static AuthSessionResponse from(AuthService.AuthSession session) {
            return new AuthSessionResponse(session.accessToken(), "bearer", UserResponse.from(session.user()));
        }
    }

    public record PatItemResponse(
            String id,
            String name,
            @JsonProperty("token_prefix") String tokenPrefix,
            List<String> scopes,
            @JsonProperty("last_used_at") Instant lastUsedAt,
            @JsonProperty("expires_at") Instant expiresAt,
            @JsonProperty("revoked_at") Instant revokedAt,
            @JsonProperty("created_at") Instant createdAt) {

        static PatItemResponse from(AuthService.PatSummary summary) {
            return new PatItemResponse(
                    summary.id(),
                    summary.name(),
                    summary.tokenPrefix(),
                    summary.scopes(),
                    summary.lastUsedAt(),
                    summary.expiresAt(),
                    summary.revokedAt(),
                    summary.createdAt());
        }
    }

    public record CreatePatResponse(PatItemResponse pat, String token) {}
}
