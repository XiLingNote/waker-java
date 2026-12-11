package com.waker.server.auth;

import com.fasterxml.jackson.core.type.TypeReference;
import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.common.json.JsonUtils;
import com.waker.storage.user.PatRecord;
import com.waker.storage.user.PatRepository;
import com.waker.storage.user.UserRecord;
import com.waker.storage.user.UserRepository;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Core authentication, user initialization, JWT/PAT verification, and PAT lifecycle service.
 */
@Service
public final class AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {};

    private final UserRepository userRepository;
    private final PatRepository patRepository;
    private final PasswordHasher passwordHasher;
    private final JwtTokenService jwtTokenService;
    private final PatTokenService patTokenService;
    private final LoginThrottle loginThrottle;
    private final AuthProperties properties;
    private final ReentrantLock initLock = new ReentrantLock();

    public AuthService(
            UserRepository userRepository,
            PatRepository patRepository,
            PasswordHasher passwordHasher,
            JwtTokenService jwtTokenService,
            PatTokenService patTokenService,
            LoginThrottle loginThrottle,
            AuthProperties properties) {
        this.userRepository = Objects.requireNonNull(userRepository, "userRepository must not be null");
        this.patRepository = Objects.requireNonNull(patRepository, "patRepository must not be null");
        this.passwordHasher = Objects.requireNonNull(passwordHasher, "passwordHasher must not be null");
        this.jwtTokenService = Objects.requireNonNull(jwtTokenService, "jwtTokenService must not be null");
        this.patTokenService = Objects.requireNonNull(patTokenService, "patTokenService must not be null");
        this.loginThrottle = Objects.requireNonNull(loginThrottle, "loginThrottle must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
    }

    public SetupStatus setupStatus() {
        boolean initialized = userRepository.countAll() > 0;
        return new SetupStatus(initialized, properties.allowRegistration());
    }

    public AuthSession initializeAdmin(String username, String email, String password) {
        validateCredentialsInput(username, password);
        initLock.lock();
        try {
            if (userRepository.countAll() > 0) {
                throw new WakerException(ErrorCode.CONFLICT, "System is already initialized");
            }
            Instant now = Instant.now();
            String userId = UUID.randomUUID().toString();
            String normalizedEmail = normalizeOptional(email);
            UserRecord admin = new UserRecord(
                    userId,
                    username.trim(),
                    normalizedEmail,
                    passwordHasher.hash(password),
                    "admin",
                    true,
                    1,
                    "{}",
                    now,
                    now);
            userRepository.create(admin);
            log.info("Initialized primary admin account userId={} username={}", userId, admin.username());
            String token = jwtTokenService.issue(admin.id(), admin.username(), admin.role(), admin.tokenVersion());
            return new AuthSession(token, toUserProfile(admin));
        } finally {
            initLock.unlock();
        }
    }

    public AuthSession register(String username, String email, String password) {
        if (!properties.allowRegistration()) {
            throw new WakerException(ErrorCode.FORBIDDEN, "Self-registration is disabled");
        }
        if (userRepository.countAll() == 0) {
            throw new WakerException(ErrorCode.CONFLICT, "System must be initialized before registration");
        }
        validateCredentialsInput(username, password);
        String trimmedUsername = username.trim();
        if (userRepository.findByUsername(trimmedUsername).isPresent()) {
            throw new WakerException(ErrorCode.CONFLICT, "Username already exists");
        }
        String normalizedEmail = normalizeOptional(email);
        if (normalizedEmail != null
                && userRepository.findByEmail(normalizedEmail).isPresent()) {
            throw new WakerException(ErrorCode.CONFLICT, "Email already registered");
        }
        Instant now = Instant.now();
        UserRecord user = new UserRecord(
                UUID.randomUUID().toString(),
                trimmedUsername,
                normalizedEmail,
                passwordHasher.hash(password),
                "user",
                true,
                1,
                "{}",
                now,
                now);
        userRepository.create(user);
        String token = jwtTokenService.issue(user.id(), user.username(), user.role(), user.tokenVersion());
        return new AuthSession(token, toUserProfile(user));
    }

    public AuthSession loginLocal(String username, String password, String clientIp) {
        if (username == null || username.isBlank() || password == null || password.isEmpty()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Username and password are required");
        }
        String trimmed = username.trim();
        String throttleKey = trimmed.toLowerCase(Locale.ROOT) + "|" + (clientIp == null ? "unknown" : clientIp);
        loginThrottle.checkAllowed(throttleKey);

        UserRecord user = userRepository.findByUsername(trimmed).orElse(null);
        if (user == null || !user.active() || !passwordHasher.matches(password, user.passwordHash())) {
            loginThrottle.recordFailure(throttleKey);
            throw new WakerException(ErrorCode.UNAUTHORIZED, "Invalid username or password");
        }
        loginThrottle.recordSuccess(throttleKey);
        String token = jwtTokenService.issue(user.id(), user.username(), user.role(), user.tokenVersion());
        return new AuthSession(token, toUserProfile(user));
    }

    public UserProfile getCurrentUser(String userId) {
        UserRecord user = userRepository
                .findById(userId)
                .orElseThrow(() -> new WakerException(ErrorCode.UNAUTHORIZED, "User not found"));
        if (!user.active()) {
            throw new WakerException(ErrorCode.UNAUTHORIZED, "User account is disabled");
        }
        return toUserProfile(user);
    }

    public void logout(String userId) {
        userRepository.bumpTokenVersion(userId);
    }

    public AuthSession changePassword(String userId, String currentPassword, String newPassword) {
        if (newPassword == null || newPassword.length() < 8) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "New password must be at least 8 characters");
        }
        UserRecord user = userRepository
                .findById(userId)
                .orElseThrow(() -> new WakerException(ErrorCode.UNAUTHORIZED, "User not found"));
        if (!passwordHasher.matches(currentPassword, user.passwordHash())) {
            throw new WakerException(ErrorCode.UNAUTHORIZED, "Current password is incorrect");
        }
        userRepository.updatePasswordAndBumpTokenVersion(userId, passwordHasher.hash(newPassword));
        UserRecord refreshed = userRepository
                .findById(userId)
                .orElseThrow(() -> new WakerException(ErrorCode.INTERNAL_ERROR, "Failed to reload user"));
        String newToken =
                jwtTokenService.issue(refreshed.id(), refreshed.username(), refreshed.role(), refreshed.tokenVersion());
        return new AuthSession(newToken, toUserProfile(refreshed));
    }

    public CreatedPat createPat(String userId, String name, List<String> scopes, Integer expiresInDays) {
        if (name == null || name.isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "PAT name is required");
        }
        PatTokenService.GeneratedPat generated = patTokenService.generate();
        Instant now = Instant.now();
        Instant expiresAt =
                (expiresInDays != null && expiresInDays > 0) ? now.plusSeconds(expiresInDays * 86400L) : null;
        List<String> safeScopes = scopes == null ? List.of() : List.copyOf(scopes);
        PatRecord record = new PatRecord(
                UUID.randomUUID().toString(),
                userId,
                name.trim(),
                generated.tokenPrefix(),
                generated.tokenDigest(),
                JsonUtils.toJson(safeScopes),
                null,
                expiresAt,
                null,
                now,
                now);
        patRepository.create(record);
        return new CreatedPat(toPatSummary(record), generated.plaintextToken());
    }

    public List<PatSummary> listPats(String userId) {
        return patRepository.listByUser(userId).stream().map(this::toPatSummary).toList();
    }

    public void revokePat(String userId, String patId) {
        int updated = patRepository.revoke(patId, userId);
        if (updated == 0) {
            throw new WakerException(ErrorCode.NOT_FOUND, "PAT not found or already revoked");
        }
    }

    public AuthenticatedUser authenticate(String rawToken) {
        if (rawToken == null || rawToken.isBlank()) {
            throw new WakerException(ErrorCode.UNAUTHORIZED, "Missing authentication token");
        }
        if (patTokenService.isPatToken(rawToken)) {
            return authenticatePat(rawToken);
        }
        return authenticateJwt(rawToken);
    }

    private AuthenticatedUser authenticateJwt(String token) {
        JwtTokenService.JwtClaims claims = jwtTokenService.verify(token);
        UserRecord user = userRepository
                .findById(claims.userId())
                .orElseThrow(() -> new WakerException(ErrorCode.UNAUTHORIZED, "User no longer exists"));
        if (!user.active()) {
            throw new WakerException(ErrorCode.UNAUTHORIZED, "User account is disabled");
        }
        if (user.tokenVersion() != claims.tokenVersion()) {
            throw new WakerException(ErrorCode.UNAUTHORIZED, "Token has been revoked");
        }
        return new AuthenticatedUser(user.id(), user.username(), user.role(), "jwt", List.of("*"));
    }

    private AuthenticatedUser authenticatePat(String rawToken) {
        String digest = patTokenService.digest(rawToken);
        PatRecord pat = patRepository
                .findByDigest(digest)
                .orElseThrow(() -> new WakerException(ErrorCode.UNAUTHORIZED, "Invalid personal access token"));
        if (pat.isRevoked() || pat.isExpired(Instant.now())) {
            throw new WakerException(ErrorCode.UNAUTHORIZED, "Personal access token is revoked or expired");
        }
        UserRecord user = userRepository
                .findById(pat.userId())
                .orElseThrow(() -> new WakerException(ErrorCode.UNAUTHORIZED, "PAT owner no longer exists"));
        if (!user.active()) {
            throw new WakerException(ErrorCode.UNAUTHORIZED, "User account is disabled");
        }
        patRepository.touchLastUsed(pat.id());
        List<String> scopes = parseScopes(pat.scopesJson());
        return new AuthenticatedUser(user.id(), user.username(), user.role(), "pat", scopes);
    }

    private List<String> parseScopes(String scopesJson) {
        if (scopesJson == null || scopesJson.isBlank()) {
            return List.of();
        }
        try {
            return JsonUtils.fromJson(scopesJson, STRING_LIST);
        } catch (Exception ex) {
            return List.of();
        }
    }

    private void validateCredentialsInput(String username, String password) {
        if (username == null || username.isBlank() || username.trim().length() < 2) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Username must be at least 2 characters");
        }
        if (password == null || password.length() < 8) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Password must be at least 8 characters");
        }
    }

    private static String normalizeOptional(String value) {
        return (value == null || value.isBlank()) ? null : value.trim();
    }

    private UserProfile toUserProfile(UserRecord user) {
        return new UserProfile(user.id(), user.username(), user.email(), user.role(), user.active(), user.createdAt());
    }

    private PatSummary toPatSummary(PatRecord pat) {
        return new PatSummary(
                pat.id(),
                pat.name(),
                pat.tokenPrefix(),
                parseScopes(pat.scopesJson()),
                pat.lastUsedAt(),
                pat.expiresAt(),
                pat.revokedAt(),
                pat.createdAt());
    }

    public record SetupStatus(boolean initialized, boolean allowRegistration) {}

    public record UserProfile(
            String id, String username, String email, String role, boolean active, Instant createdAt) {}

    public record AuthSession(String accessToken, UserProfile user) {}

    public record PatSummary(
            String id,
            String name,
            String tokenPrefix,
            List<String> scopes,
            Instant lastUsedAt,
            Instant expiresAt,
            Instant revokedAt,
            Instant createdAt) {}

    public record CreatedPat(PatSummary pat, String token) {}
}
