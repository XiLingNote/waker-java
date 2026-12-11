package com.waker.runtime.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.common.json.JsonUtils;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

/**
 * Thread-safe OAuth token store for MCP servers with per-key {@link ReentrantLock} single-flight
 * refresh protection (virtual-thread safe, no {@code synchronized}).
 */
public final class McpOAuthTokenStore {

    private static final String GLOBAL_OWNER = "global";

    public record OAuthToken(String accessToken, String refreshToken, String tokenType, Instant expiresAt) {

        public OAuthToken(String accessToken, String refreshToken, Instant expiresAt) {
            this(accessToken, refreshToken, "Bearer", expiresAt);
        }

        public OAuthToken {
            tokenType = (tokenType == null || tokenType.isBlank()) ? "Bearer" : tokenType.trim();
        }

        public boolean isExpired(Instant now) {
            return expiresAt != null && !expiresAt.isAfter(now);
        }

        public boolean isExpiringWithin(Duration skew, Instant now) {
            if (expiresAt == null) {
                return false;
            }
            Duration effectiveSkew = (skew == null || skew.isNegative()) ? Duration.ZERO : skew;
            return !expiresAt.isAfter(now.plus(effectiveSkew));
        }

        public String toAuthorizationHeader() {
            return tokenType + " " + accessToken;
        }
    }

    @FunctionalInterface
    public interface TokenRefreshProvider {
        OAuthToken refresh(String ownerKey, McpServerConfig config, OAuthToken previousToken);
    }

    private final ConcurrentHashMap<String, OAuthToken> tokens = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ReentrantLock> keyLocks = new ConcurrentHashMap<>();
    private final Clock clock;
    private final TokenRefreshProvider defaultRefreshProvider;

    public McpOAuthTokenStore() {
        this(Clock.systemUTC(), null);
    }

    public McpOAuthTokenStore(Clock clock) {
        this(clock, null);
    }

    public McpOAuthTokenStore(Clock clock, TokenRefreshProvider defaultRefreshProvider) {
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.defaultRefreshProvider = defaultRefreshProvider;
    }

    public void save(String ownerKey, String serverName, OAuthToken token) {
        Objects.requireNonNull(token, "token must not be null");
        if (token.accessToken() == null || token.accessToken().isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "OAuth accessToken must not be blank");
        }
        tokens.put(cacheKey(ownerKey, serverName), token);
    }

    public Optional<OAuthToken> find(String ownerKey, String serverName) {
        return Optional.ofNullable(tokens.get(cacheKey(ownerKey, serverName)));
    }

    public Optional<OAuthToken> findValid(String ownerKey, String serverName) {
        Instant now = clock.instant();
        return find(ownerKey, serverName).filter(token -> !token.isExpired(now));
    }

    public void delete(String ownerKey, String serverName) {
        tokens.remove(cacheKey(ownerKey, serverName));
    }

    public void clear() {
        tokens.clear();
    }

    public OAuthToken getOrRefresh(String ownerKey, McpServerConfig config) {
        return getOrRefresh(ownerKey, config, defaultRefreshProvider);
    }

    /**
     * Return a cached non-expiring token or perform a single-flight refresh guarded by a per-key {@link ReentrantLock}.
     */
    public OAuthToken getOrRefresh(String ownerKey, McpServerConfig config, TokenRefreshProvider refreshProvider) {
        Objects.requireNonNull(config, "config must not be null");
        if (config.name() == null || config.name().isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "MCP server name must not be blank");
        }

        String key = cacheKey(ownerKey, config.name());
        Duration skew = config.oauth().refreshSkew();
        Instant now = clock.instant();

        OAuthToken cached = tokens.get(key);
        if (cached != null && !cached.isExpiringWithin(skew, now)) {
            return cached;
        }

        TokenRefreshProvider activeProvider = refreshProvider != null ? refreshProvider : defaultRefreshProvider;
        if (activeProvider == null) {
            if (cached != null && !cached.isExpired(now)) {
                return cached;
            }
            throw new WakerException(
                    ErrorCode.UNAUTHORIZED, "No valid OAuth token or refresh provider for MCP server " + config.name());
        }

        ReentrantLock lock = keyLocks.computeIfAbsent(key, ignored -> new ReentrantLock());
        lock.lock();
        try {
            OAuthToken latest = tokens.get(key);
            Instant lockedNow = clock.instant();
            if (latest != null && !latest.isExpiringWithin(skew, lockedNow)) {
                return latest;
            }

            OAuthToken refreshed;
            try {
                refreshed = activeProvider.refresh(normalizeOwner(ownerKey), config, latest);
            } catch (WakerException ex) {
                throw ex;
            } catch (Exception ex) {
                throw new WakerException(
                        ErrorCode.UNAUTHORIZED, "Failed to refresh OAuth token for MCP server " + config.name(), ex);
            }

            if (refreshed == null
                    || refreshed.accessToken() == null
                    || refreshed.accessToken().isBlank()) {
                tokens.remove(key);
                throw new WakerException(
                        ErrorCode.UNAUTHORIZED,
                        "OAuth refresh returned empty accessToken for MCP server " + config.name());
            }
            if (refreshed.isExpired(clock.instant())) {
                tokens.remove(key);
                throw new WakerException(
                        ErrorCode.UNAUTHORIZED,
                        "OAuth refresh returned an already-expired token for MCP server " + config.name());
            }

            tokens.put(key, refreshed);
            return refreshed;
        } finally {
            lock.unlock();
        }
    }

    public static String cacheKey(String ownerKey, String serverName) {
        if (serverName == null || serverName.isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "serverName must not be blank");
        }
        return normalizeOwner(ownerKey) + "::" + serverName.trim();
    }

    private static String normalizeOwner(String ownerKey) {
        return (ownerKey == null || ownerKey.isBlank()) ? GLOBAL_OWNER : ownerKey.trim();
    }

    /**
     * Standard OAuth 2.0 HTTP token endpoint refresher supporting {@code refresh_token} and {@code client_credentials}
     * grants without hardcoded credentials.
     */
    public static final class HttpOAuthTokenRefresher implements TokenRefreshProvider {

        private final HttpClient httpClient;
        private final Function<String, String> envLookup;
        private final Clock clock;

        public HttpOAuthTokenRefresher(HttpClient httpClient, Function<String, String> envLookup, Clock clock) {
            this.httpClient = Objects.requireNonNull(httpClient, "httpClient must not be null");
            this.envLookup = Objects.requireNonNull(envLookup, "envLookup must not be null");
            this.clock = Objects.requireNonNull(clock, "clock must not be null");
        }

        public static HttpOAuthTokenRefresher createDefault() {
            return new HttpOAuthTokenRefresher(
                    HttpClient.newBuilder()
                            .connectTimeout(Duration.ofSeconds(10))
                            .build(),
                    System::getenv,
                    Clock.systemUTC());
        }

        @Override
        public OAuthToken refresh(String ownerKey, McpServerConfig config, OAuthToken previousToken) {
            McpServerConfig.OAuthConfig oauth = config.oauth();
            if (!oauth.enabled() || oauth.tokenEndpoint() == null) {
                throw new WakerException(
                        ErrorCode.UNAUTHORIZED,
                        "OAuth token refresh requires an enabled OAuth tokenEndpoint for server " + config.name());
            }
            String endpoint = config.resolvePlaceholders(oauth.tokenEndpoint(), envLookup);
            String clientId = oauth.clientId() == null ? null : config.resolvePlaceholders(oauth.clientId(), envLookup);
            String clientSecret =
                    oauth.clientSecret() == null ? null : config.resolvePlaceholders(oauth.clientSecret(), envLookup);

            StringBuilder form = new StringBuilder();
            if (previousToken != null
                    && previousToken.refreshToken() != null
                    && !previousToken.refreshToken().isBlank()) {
                appendForm(form, "grant_type", "refresh_token");
                appendForm(form, "refresh_token", previousToken.refreshToken());
            } else {
                appendForm(form, "grant_type", "client_credentials");
            }
            if (clientId != null) {
                appendForm(form, "client_id", clientId);
            }
            if (clientSecret != null) {
                appendForm(form, "client_secret", clientSecret);
            }
            if (oauth.scope() != null) {
                appendForm(form, "scope", oauth.scope());
            }

            HttpRequest request = HttpRequest.newBuilder(URI.create(endpoint))
                    .timeout(config.timeout())
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(form.toString()))
                    .build();

            try {
                HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() < 200 || response.statusCode() >= 300) {
                    throw new WakerException(
                            ErrorCode.UNAUTHORIZED,
                            "OAuth token endpoint returned status " + response.statusCode() + " for " + config.name());
                }
                JsonNode root = JsonUtils.readTree(response.body());
                String accessToken = root.path("access_token").asText("");
                if (accessToken.isBlank()) {
                    throw new WakerException(
                            ErrorCode.UNAUTHORIZED, "OAuth response missing access_token for " + config.name());
                }
                String refreshToken = root.path("refresh_token").asText(null);
                if ((refreshToken == null || refreshToken.isBlank()) && previousToken != null) {
                    refreshToken = previousToken.refreshToken();
                }
                String tokenType = root.path("token_type").asText("Bearer");
                long expiresIn = root.path("expires_in").asLong(3600L);
                Instant expiresAt = expiresIn > 0 ? clock.instant().plusSeconds(expiresIn) : null;
                return new OAuthToken(accessToken, refreshToken, tokenType, expiresAt);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new WakerException(
                        ErrorCode.UNAUTHORIZED, "Interrupted during OAuth token refresh for " + config.name(), ex);
            } catch (IOException ex) {
                throw new WakerException(
                        ErrorCode.UNAUTHORIZED, "I/O error refreshing OAuth token for " + config.name(), ex);
            }
        }

        private static void appendForm(StringBuilder form, String key, String value) {
            if (!form.isEmpty()) {
                form.append('&');
            }
            form.append(URLEncoder.encode(key, StandardCharsets.UTF_8))
                    .append('=')
                    .append(URLEncoder.encode(value, StandardCharsets.UTF_8));
        }
    }
}
