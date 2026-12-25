package com.waker.server.auth;

import com.fasterxml.jackson.core.type.TypeReference;
import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.common.json.JsonUtils;
import com.waker.storage.user.PatRecord;
import com.waker.storage.user.PatRepository;
import com.waker.storage.user.UserRecord;
import com.waker.storage.user.UserRepository;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Core authentication, user initialization, JWT/PAT verification, user preferences persistence, and PAT lifecycle service.
 */
@Service
public final class AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {};
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    public static final Set<String> ALLOWED_PREFERENCE_KEYS = Set.of(
            "notification_enabled", "model_name", "mode", "reasoning_effort", "locale", "workspace_mode", "theme");

    private static final Set<String> ALLOWED_AGENT_MODES = Set.of("flash", "thinking", "pro", "ultra");
    private static final Set<String> ALLOWED_WORKSPACE_MODES = Set.of("console", "research");
    private static final Set<String> ALLOWED_REASONING_EFFORTS = Set.of("minimal", "low", "medium", "high");
    private static final Set<String> ALLOWED_THEMES = Set.of("system", "light", "dark");

    private final UserRepository userRepository;
    private final PatRepository patRepository;
    private final PasswordHasher passwordHasher;
    private final JwtTokenService jwtTokenService;
    private final PatTokenService patTokenService;
    private final LoginThrottle loginThrottle;
    private final AuthProperties properties;
    private final ReentrantLock initLock = new ReentrantLock();
    private final ReentrantLock adminUserLock = new ReentrantLock();
    private final ConcurrentHashMap<String, ReentrantLock> preferenceLocks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> anonymousPreferencesFallback = new ConcurrentHashMap<>();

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
        return new SetupStatus(initialized, properties.allowRegistration(), properties.requiresBootstrapToken());
    }

    public AuthSession initializeAdmin(String username, String email, String password) {
        return initializeAdmin(username, email, password, null);
    }

    public AuthSession initializeAdmin(String username, String email, String password, String bootstrapToken) {
        validateCredentialsInput(username, password);
        initLock.lock();
        try {
            if (userRepository.countAll() > 0) {
                throw new WakerException(ErrorCode.CONFLICT, "System is already initialized");
            }
            if (properties.requiresBootstrapToken()) {
                if (bootstrapToken == null || bootstrapToken.isBlank()) {
                    throw new WakerException(
                            ErrorCode.FORBIDDEN, "Bootstrap token is required to initialize the primary admin account");
                }
                byte[] expected = properties.bootstrapToken().getBytes(StandardCharsets.UTF_8);
                byte[] provided = bootstrapToken.trim().getBytes(StandardCharsets.UTF_8);
                if (!MessageDigest.isEqual(expected, provided)) {
                    throw new WakerException(ErrorCode.FORBIDDEN, "Invalid bootstrap token");
                }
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

    public List<UserProfile> listAllUsers(AuthenticatedUser actor) {
        requireAdmin(actor);
        return userRepository.listAll().stream().map(this::toUserProfile).toList();
    }

    public UserProfile setUserActive(AuthenticatedUser actor, String targetUserId, boolean active) {
        requireAdmin(actor);
        if (targetUserId == null || targetUserId.isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "target userId must not be blank");
        }
        String normalizedTargetId = targetUserId.trim();
        adminUserLock.lock();
        try {
            UserRecord target = userRepository
                    .findById(normalizedTargetId)
                    .orElseThrow(
                            () -> new WakerException(ErrorCode.NOT_FOUND, "User not found: " + normalizedTargetId));
            if (!active) {
                if (Objects.equals(actor.userId(), target.id())) {
                    throw new WakerException(ErrorCode.CONFLICT, "Cannot disable your own account");
                }
                if (target.isAdmin() && target.active() && userRepository.countActiveAdmins() <= 1) {
                    throw new WakerException(ErrorCode.CONFLICT, "Cannot disable the last active admin");
                }
            }
            userRepository.setActive(target.id(), active);
            if (!active) {
                userRepository.bumpTokenVersion(target.id());
            }
            UserRecord updated = userRepository
                    .findById(target.id())
                    .orElseThrow(() -> new WakerException(ErrorCode.INTERNAL_ERROR, "Failed to reload user"));
            log.info(
                    "Admin userId={} updated account userId={} active={}",
                    actor.userId(),
                    updated.id(),
                    updated.active());
            return toUserProfile(updated);
        } finally {
            adminUserLock.unlock();
        }
    }

    private static void requireAdmin(AuthenticatedUser actor) {
        if (actor == null || !actor.isAdmin()) {
            throw new WakerException(ErrorCode.FORBIDDEN, "Admin privileges required");
        }
    }

    public void logout(String userId) {
        userRepository.bumpTokenVersion(userId);
    }

    public Map<String, Object> getUserPreferences(String userId) {
        String rawJson = loadPreferencesJson(userId);
        Map<String, Object> stored = normalizeLoadedPreferences(parsePreferencesMap(rawJson));
        return projectPreferenceResponse(stored);
    }

    public Map<String, Object> patchUserPreferences(String userId, Map<String, Object> patch) {
        ReentrantLock lock = preferenceLocks.computeIfAbsent(userId, ignored -> new ReentrantLock());
        lock.lock();
        try {
            String rawJson = loadPreferencesJson(userId);
            Map<String, Object> next = new LinkedHashMap<>(normalizeLoadedPreferences(parsePreferencesMap(rawJson)));
            if (patch != null && !patch.isEmpty()) {
                for (Map.Entry<String, Object> entry : patch.entrySet()) {
                    String key = entry.getKey();
                    if (!ALLOWED_PREFERENCE_KEYS.contains(key)) {
                        continue;
                    }
                    Object rawValue = entry.getValue();
                    if (rawValue == null) {
                        next.remove(key);
                        continue;
                    }
                    Object normalized = validateAndNormalizePreferenceValue(key, rawValue);
                    if (normalized == null) {
                        next.remove(key);
                    } else {
                        next.put(key, normalized);
                    }
                }
            }
            String serialized = JsonUtils.toJson(next);
            int updated = userRepository.updatePreferencesJson(userId, serialized);
            if (updated == 0) {
                if (!properties.isEnabled()) {
                    anonymousPreferencesFallback.put(userId, serialized);
                } else {
                    throw new WakerException(ErrorCode.UNAUTHORIZED, "User not found");
                }
            }
            return projectPreferenceResponse(next);
        } finally {
            lock.unlock();
        }
    }

    private String loadPreferencesJson(String userId) {
        if (userId == null || userId.isBlank()) {
            throw new WakerException(ErrorCode.UNAUTHORIZED, "Authentication required");
        }
        Optional<String> persisted = userRepository.findPreferencesJson(userId);
        if (persisted.isPresent()) {
            return persisted.get();
        }
        if (!properties.isEnabled()) {
            return anonymousPreferencesFallback.getOrDefault(userId, "{}");
        }
        throw new WakerException(ErrorCode.UNAUTHORIZED, "User not found");
    }

    private static Map<String, Object> parsePreferencesMap(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) {
            return Map.of();
        }
        try {
            Map<String, Object> parsed = JsonUtils.fromJson(rawJson, MAP_TYPE);
            return parsed == null ? Map.of() : parsed;
        } catch (Exception ex) {
            log.warn("Failed to parse persisted user preferences_json; falling back to empty map: {}", ex.getMessage());
            return Map.of();
        }
    }

    /**
     * Smoothly migrates legacy records that mistakenly stored {@code console|research} under {@code mode}
     * into {@code workspace_mode} without polluting the 4-tier agent session {@code mode}.
     */
    private static Map<String, Object> normalizeLoadedPreferences(Map<String, Object> stored) {
        Map<String, Object> normalized = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : stored.entrySet()) {
            if (ALLOWED_PREFERENCE_KEYS.contains(entry.getKey()) && entry.getValue() != null) {
                normalized.put(entry.getKey(), entry.getValue());
            }
        }
        Object rawMode = normalized.get("mode");
        if (rawMode instanceof String modeStr) {
            String lower = modeStr.trim().toLowerCase(Locale.ROOT);
            if (ALLOWED_WORKSPACE_MODES.contains(lower)) {
                normalized.remove("mode");
                normalized.putIfAbsent("workspace_mode", lower);
            } else if (ALLOWED_AGENT_MODES.contains(lower)) {
                normalized.put("mode", lower);
            } else {
                normalized.remove("mode");
            }
        }
        return normalized;
    }

    private static Object validateAndNormalizePreferenceValue(String key, Object value) {
        return switch (key) {
            case "notification_enabled" -> {
                if (value instanceof Boolean b) {
                    yield b;
                }
                throw new WakerException(ErrorCode.INVALID_ARGUMENT, "notification_enabled must be a boolean");
            }
            case "mode" -> normalizeEnumPreference(key, value, ALLOWED_AGENT_MODES);
            case "workspace_mode" -> normalizeEnumPreference(key, value, ALLOWED_WORKSPACE_MODES);
            case "reasoning_effort" -> normalizeEnumPreference(key, value, ALLOWED_REASONING_EFFORTS);
            case "theme" -> normalizeEnumPreference(key, value, ALLOWED_THEMES);
            case "model_name", "locale" -> {
                if (!(value instanceof String str)) {
                    throw new WakerException(ErrorCode.INVALID_ARGUMENT, key + " must be a string");
                }
                String trimmed = str.trim();
                yield trimmed.isEmpty() ? null : trimmed;
            }
            default -> throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Unsupported preference key: " + key);
        };
    }

    private static String normalizeEnumPreference(String key, Object value, Set<String> allowed) {
        if (!(value instanceof String str)) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, key + " must be a string");
        }
        String trimmed = str.trim().toLowerCase(Locale.ROOT);
        if (trimmed.isEmpty()) {
            return null;
        }
        if (!allowed.contains(trimmed)) {
            throw new WakerException(
                    ErrorCode.INVALID_ARGUMENT,
                    "Unsupported value for " + key + ": '" + value + "' (allowed: " + allowed + ")");
        }
        return trimmed;
    }

    private static Map<String, Object> projectPreferenceResponse(Map<String, Object> stored) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("notification_enabled", stored.get("notification_enabled"));
        result.put("model_name", stored.get("model_name"));
        result.put("mode", stored.get("mode"));
        result.put("reasoning_effort", stored.get("reasoning_effort"));
        result.put("locale", stored.get("locale"));
        result.put("workspace_mode", stored.get("workspace_mode"));
        result.put("theme", stored.get("theme"));
        return result;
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

    public record SetupStatus(boolean initialized, boolean allowRegistration, boolean bootstrapTokenRequired) {
        public SetupStatus(boolean initialized, boolean allowRegistration) {
            this(initialized, allowRegistration, false);
        }
    }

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
