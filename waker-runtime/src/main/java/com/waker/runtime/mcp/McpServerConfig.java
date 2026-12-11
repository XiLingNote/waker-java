package com.waker.runtime.mcp;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import java.net.URI;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Configuration for an MCP server connection including transport mode, environment variable
 * whitelist and {@code ${ENV_VAR}} placeholder resolution, tool allow/deny filtering, timeouts,
 * and OAuth settings.
 */
public record McpServerConfig(
        String name,
        Scope scope,
        Transport transport,
        String url,
        String command,
        List<String> args,
        Map<String, String> env,
        Set<String> allowedEnvVars,
        Map<String, String> headers,
        Map<String, String> queryParams,
        List<String> allowTools,
        List<String> denyTools,
        boolean defaultToolsEnabled,
        boolean prefixToolNames,
        Duration timeout,
        Duration initializationTimeout,
        Duration idleTtl,
        boolean enabled,
        String ownerUserId,
        OAuthConfig oauth) {

    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(30);
    public static final Duration DEFAULT_INITIALIZATION_TIMEOUT = Duration.ofSeconds(15);

    private static final Pattern PLACEHOLDER_PATTERN = Pattern.compile("\\$\\{([A-Za-z_][A-Za-z0-9_]*)(?::([^}]*))?}");
    private static final Pattern VALID_NAME_PATTERN = Pattern.compile("^[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}$");
    private static final Set<String> DANGEROUS_ENV_VARS =
            Set.of("LD_PRELOAD", "LD_LIBRARY_PATH", "DYLD_INSERT_LIBRARIES", "DYLD_LIBRARY_PATH");

    public enum Scope {
        GLOBAL,
        PERSONAL
    }

    public enum Transport {
        STDIO,
        SSE,
        STREAMABLE_HTTP;

        public static Transport fromString(String value) {
            if (value == null || value.isBlank()) {
                return STDIO;
            }
            String normalized = value.trim().toLowerCase(Locale.ROOT).replace('_', '-');
            return switch (normalized) {
                case "stdio" -> STDIO;
                case "sse" -> SSE;
                case "streamable-http", "streamablehttp", "http" -> STREAMABLE_HTTP;
                default -> throw new WakerException(
                        ErrorCode.INVALID_ARGUMENT, "Unsupported MCP transport mode: " + value);
            };
        }
    }

    public record OAuthConfig(
            boolean enabled,
            String tokenEndpoint,
            String clientId,
            String clientSecret,
            String scope,
            Duration refreshSkew) {

        public static final Duration DEFAULT_REFRESH_SKEW = Duration.ofSeconds(30);

        public OAuthConfig {
            tokenEndpoint = trimToNull(tokenEndpoint);
            clientId = trimToNull(clientId);
            clientSecret = trimToNull(clientSecret);
            scope = trimToNull(scope);
            refreshSkew = refreshSkew == null ? DEFAULT_REFRESH_SKEW : refreshSkew;
        }

        public static OAuthConfig disabled() {
            return new OAuthConfig(false, null, null, null, null, DEFAULT_REFRESH_SKEW);
        }

        public void validate() {
            if (!enabled) {
                return;
            }
            if (refreshSkew.isNegative()) {
                throw new WakerException(ErrorCode.INVALID_ARGUMENT, "OAuth refreshSkew must not be negative");
            }
            if (tokenEndpoint != null && !hasPlaceholders(tokenEndpoint)) {
                validateHttpUri(tokenEndpoint, "OAuth tokenEndpoint");
            }
        }
    }

    public McpServerConfig {
        name = trimToNull(name);
        scope = scope == null ? Scope.GLOBAL : scope;
        transport = transport == null ? Transport.STDIO : transport;
        url = trimToNull(url);
        command = trimToNull(command);
        args = sanitizeList(args);
        env = sanitizeMap(env);
        allowedEnvVars = sanitizeSet(allowedEnvVars);
        headers = sanitizeMap(headers);
        queryParams = sanitizeMap(queryParams);
        allowTools = sanitizeList(allowTools);
        denyTools = sanitizeList(denyTools);
        timeout = timeout == null ? DEFAULT_TIMEOUT : timeout;
        initializationTimeout = initializationTimeout == null ? DEFAULT_INITIALIZATION_TIMEOUT : initializationTimeout;
        ownerUserId = trimToNull(ownerUserId);
        oauth = oauth == null ? OAuthConfig.disabled() : oauth;
    }

    public static Builder builder() {
        return new Builder();
    }

    public Builder toBuilder() {
        return new Builder()
                .name(name)
                .scope(scope)
                .transport(transport)
                .url(url)
                .command(command)
                .args(args)
                .env(env)
                .allowedEnvVars(allowedEnvVars)
                .headers(headers)
                .queryParams(queryParams)
                .allowTools(allowTools)
                .denyTools(denyTools)
                .defaultToolsEnabled(defaultToolsEnabled)
                .prefixToolNames(prefixToolNames)
                .timeout(timeout)
                .initializationTimeout(initializationTimeout)
                .idleTtl(idleTtl)
                .enabled(enabled)
                .ownerUserId(ownerUserId)
                .oauth(oauth);
    }

    /**
     * Validate structural correctness, transport requirements, timeouts, and environment policy.
     */
    public void validate() {
        if (name == null || !VALID_NAME_PATTERN.matcher(name).matches()) {
            throw new WakerException(
                    ErrorCode.INVALID_ARGUMENT,
                    "MCP server name must match " + VALID_NAME_PATTERN.pattern() + ", got: " + name);
        }
        if (timeout.isNegative() || timeout.isZero()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "MCP timeout must be positive for server: " + name);
        }
        if (initializationTimeout.isNegative() || initializationTimeout.isZero()) {
            throw new WakerException(
                    ErrorCode.INVALID_ARGUMENT, "MCP initializationTimeout must be positive for server: " + name);
        }
        if (idleTtl != null && (idleTtl.isNegative() || idleTtl.isZero())) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "MCP idleTtl must be positive for server: " + name);
        }
        if (transport == Transport.STDIO) {
            if (command == null) {
                throw new WakerException(
                        ErrorCode.INVALID_ARGUMENT, "STDIO MCP server requires a non-blank command: " + name);
            }
        } else {
            if (url == null) {
                throw new WakerException(
                        ErrorCode.INVALID_ARGUMENT, transport + " MCP server requires a non-blank url: " + name);
            }
            if (!hasPlaceholders(url)) {
                validateHttpUri(url, "MCP server url (" + name + ")");
            }
        }
        for (String envKey : env.keySet()) {
            validateEnvVariableAccess(envKey);
        }
        oauth.validate();
    }

    /**
     * Determine whether a tool exposed by this server is permitted by deny/allow lists.
     */
    public boolean isToolAllowed(String toolName) {
        if (toolName == null || toolName.isBlank()) {
            return false;
        }
        String candidate = toolName.trim();
        if (denyTools.contains(candidate)) {
            return false;
        }
        if (!allowTools.isEmpty()) {
            return allowTools.contains(candidate);
        }
        return defaultToolsEnabled;
    }

    /**
     * Resolve STDIO process environment using strict whitelist filtering and {@code ${ENV_VAR}} substitution.
     */
    public Map<String, String> resolveEnvironment(Function<String, String> envLookup) {
        Function<String, String> lookup = Objects.requireNonNull(envLookup, "envLookup must not be null");
        Map<String, String> resolved = new LinkedHashMap<>();

        for (String whitelistedVar : allowedEnvVars) {
            validateNotDangerousEnv(whitelistedVar);
            if (!env.containsKey(whitelistedVar)) {
                String value = lookup.apply(whitelistedVar);
                if (value != null) {
                    resolved.put(whitelistedVar, value);
                }
            }
        }

        for (Map.Entry<String, String> entry : env.entrySet()) {
            String key = entry.getKey();
            validateEnvVariableAccess(key);
            resolved.put(key, resolvePlaceholders(entry.getValue(), lookup));
        }

        return Collections.unmodifiableMap(resolved);
    }

    public List<String> resolveArgs(Function<String, String> envLookup) {
        Function<String, String> lookup = Objects.requireNonNull(envLookup, "envLookup must not be null");
        return args.stream().map(arg -> resolvePlaceholders(arg, lookup)).toList();
    }

    public Map<String, String> resolveHeaders(Function<String, String> envLookup) {
        return resolveMapValues(headers, envLookup);
    }

    public Map<String, String> resolveQueryParams(Function<String, String> envLookup) {
        return resolveMapValues(queryParams, envLookup);
    }

    public String resolveUrl(Function<String, String> envLookup) {
        if (url == null) {
            return null;
        }
        String resolved = resolvePlaceholders(url, Objects.requireNonNull(envLookup, "envLookup must not be null"));
        validateHttpUri(resolved, "MCP server url (" + name + ")");
        return resolved;
    }

    public String resolvePlaceholders(String template, Function<String, String> envLookup) {
        if (template == null || template.isEmpty()) {
            return template;
        }
        Matcher matcher = PLACEHOLDER_PATTERN.matcher(template);
        StringBuilder sb = new StringBuilder();
        while (matcher.find()) {
            String varName = matcher.group(1);
            String defaultValue = matcher.group(2);
            validatePlaceholderAccess(varName);
            String value = envLookup.apply(varName);
            if (value == null) {
                if (defaultValue != null) {
                    value = defaultValue;
                } else {
                    throw new WakerException(
                            ErrorCode.INVALID_ARGUMENT,
                            "Unresolved environment variable placeholder ${" + varName + "} for MCP server " + name);
                }
            }
            matcher.appendReplacement(sb, Matcher.quoteReplacement(value));
        }
        matcher.appendTail(sb);
        return sb.toString();
    }

    private Map<String, String> resolveMapValues(Map<String, String> source, Function<String, String> envLookup) {
        Function<String, String> lookup = Objects.requireNonNull(envLookup, "envLookup must not be null");
        if (source.isEmpty()) {
            return Map.of();
        }
        Map<String, String> resolved = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : source.entrySet()) {
            resolved.put(entry.getKey(), resolvePlaceholders(entry.getValue(), lookup));
        }
        return Collections.unmodifiableMap(resolved);
    }

    private void validateEnvVariableAccess(String envKey) {
        validateNotDangerousEnv(envKey);
        if (!allowedEnvVars.isEmpty() && !allowedEnvVars.contains(envKey)) {
            throw new WakerException(
                    ErrorCode.FORBIDDEN,
                    "Environment variable '" + envKey + "' is not in allowedEnvVars for MCP server " + name);
        }
    }

    private void validatePlaceholderAccess(String varName) {
        validateNotDangerousEnv(varName);
        if (!allowedEnvVars.isEmpty() && !allowedEnvVars.contains(varName)) {
            throw new WakerException(
                    ErrorCode.FORBIDDEN,
                    "Placeholder variable '${" + varName + "}' is not in allowedEnvVars for MCP server " + name);
        }
    }

    private static void validateNotDangerousEnv(String varName) {
        if (DANGEROUS_ENV_VARS.contains(varName.toUpperCase(Locale.ROOT))) {
            throw new WakerException(
                    ErrorCode.FORBIDDEN, "Dangerous dynamic linker environment variable rejected: " + varName);
        }
    }

    private static boolean hasPlaceholders(String value) {
        return PLACEHOLDER_PATTERN.matcher(value).find();
    }

    private static void validateHttpUri(String rawUrl, String label) {
        URI uri;
        try {
            uri = URI.create(rawUrl);
        } catch (IllegalArgumentException ex) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, label + " is not a valid URI: " + rawUrl, ex);
        }
        String scheme = uri.getScheme();
        if (scheme == null
                || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))
                || uri.getHost() == null
                || uri.getHost().isBlank()) {
            throw new WakerException(
                    ErrorCode.INVALID_ARGUMENT, label + " must be a valid http(s) URI with host: " + rawUrl);
        }
    }

    private static String trimToNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }

    private static List<String> sanitizeList(List<String> values) {
        if (values == null || values.isEmpty()) {
            return List.of();
        }
        return values.stream()
                .filter(Objects::nonNull)
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
    }

    private static Set<String> sanitizeSet(Set<String> values) {
        if (values == null || values.isEmpty()) {
            return Set.of();
        }
        LinkedHashSet<String> set = new LinkedHashSet<>();
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                set.add(value.trim());
            }
        }
        return Collections.unmodifiableSet(set);
    }

    private static Map<String, String> sanitizeMap(Map<String, String> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        Map<String, String> result = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : source.entrySet()) {
            if (entry.getKey() != null && !entry.getKey().isBlank() && entry.getValue() != null) {
                result.put(entry.getKey().trim(), entry.getValue());
            }
        }
        return Collections.unmodifiableMap(result);
    }

    public static final class Builder {
        private String name;
        private Scope scope = Scope.GLOBAL;
        private Transport transport = Transport.STDIO;
        private String url;
        private String command;
        private List<String> args = List.of();
        private Map<String, String> env = Map.of();
        private Set<String> allowedEnvVars = Set.of();
        private Map<String, String> headers = Map.of();
        private Map<String, String> queryParams = Map.of();
        private List<String> allowTools = List.of();
        private List<String> denyTools = List.of();
        private boolean defaultToolsEnabled = true;
        private boolean prefixToolNames;
        private Duration timeout = DEFAULT_TIMEOUT;
        private Duration initializationTimeout = DEFAULT_INITIALIZATION_TIMEOUT;
        private Duration idleTtl;
        private boolean enabled = true;
        private String ownerUserId;
        private OAuthConfig oauth = OAuthConfig.disabled();

        public Builder name(String name) {
            this.name = name;
            return this;
        }

        public Builder scope(Scope scope) {
            this.scope = scope;
            return this;
        }

        public Builder transport(Transport transport) {
            this.transport = transport;
            return this;
        }

        public Builder transport(String transport) {
            this.transport = Transport.fromString(transport);
            return this;
        }

        public Builder url(String url) {
            this.url = url;
            return this;
        }

        public Builder command(String command) {
            this.command = command;
            return this;
        }

        public Builder args(List<String> args) {
            this.args = args == null ? List.of() : List.copyOf(args);
            return this;
        }

        public Builder env(Map<String, String> env) {
            this.env = env == null ? Map.of() : Map.copyOf(env);
            return this;
        }

        public Builder allowedEnvVars(Set<String> allowedEnvVars) {
            this.allowedEnvVars = allowedEnvVars == null ? Set.of() : Set.copyOf(allowedEnvVars);
            return this;
        }

        public Builder headers(Map<String, String> headers) {
            this.headers = headers == null ? Map.of() : Map.copyOf(headers);
            return this;
        }

        public Builder queryParams(Map<String, String> queryParams) {
            this.queryParams = queryParams == null ? Map.of() : Map.copyOf(queryParams);
            return this;
        }

        public Builder allowTools(List<String> allowTools) {
            this.allowTools = allowTools == null ? List.of() : List.copyOf(allowTools);
            return this;
        }

        public Builder denyTools(List<String> denyTools) {
            this.denyTools = denyTools == null ? List.of() : List.copyOf(denyTools);
            return this;
        }

        public Builder defaultToolsEnabled(boolean defaultToolsEnabled) {
            this.defaultToolsEnabled = defaultToolsEnabled;
            return this;
        }

        public Builder prefixToolNames(boolean prefixToolNames) {
            this.prefixToolNames = prefixToolNames;
            return this;
        }

        public Builder timeout(Duration timeout) {
            this.timeout = timeout;
            return this;
        }

        public Builder initializationTimeout(Duration initializationTimeout) {
            this.initializationTimeout = initializationTimeout;
            return this;
        }

        public Builder idleTtl(Duration idleTtl) {
            this.idleTtl = idleTtl;
            return this;
        }

        public Builder enabled(boolean enabled) {
            this.enabled = enabled;
            return this;
        }

        public Builder ownerUserId(String ownerUserId) {
            this.ownerUserId = ownerUserId;
            return this;
        }

        public Builder oauth(OAuthConfig oauth) {
            this.oauth = oauth;
            return this;
        }

        public McpServerConfig build() {
            return new McpServerConfig(
                    name,
                    scope,
                    transport,
                    url,
                    command,
                    args,
                    env,
                    allowedEnvVars,
                    headers,
                    queryParams,
                    allowTools,
                    denyTools,
                    defaultToolsEnabled,
                    prefixToolNames,
                    timeout,
                    initializationTimeout,
                    idleTtl,
                    enabled,
                    ownerUserId,
                    oauth);
        }
    }
}
