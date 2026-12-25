package com.waker.server.config;

import com.waker.runtime.config.WakerRuntimeProperties;
import com.waker.runtime.llm.DefaultWakerLlmModelFactory;
import com.waker.runtime.llm.WakerLlmModelFactory;
import com.waker.server.auth.AuthProperties;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Fail-fast startup configuration validator surfacing unedited {@code .env.example} placeholders,
 * invalid LLM endpoint URLs, weak JWT secrets, and missing required LLM credentials at boot time
 * rather than deferring errors to the first user request.
 */
@Component
public final class WakerStartupConfigValidator implements SmartInitializingSingleton {

    private static final Logger log = LoggerFactory.getLogger(WakerStartupConfigValidator.class);
    private static final String EXAMPLE_PLACEHOLDER_PREFIX = "replace-with-";
    private static final int MIN_JWT_SECRET_BYTES = 32;
    private static final java.util.Set<String> KNOWN_INSECURE_DEFAULTS = java.util.Set.of(
            AuthProperties.DEFAULT_DEV_JWT_SECRET.toLowerCase(Locale.ROOT),
            "change_me",
            "change_me_in_env",
            "changeme");

    private final Environment environment;
    private final AuthProperties authProperties;
    private final WakerRuntimeProperties runtimeProperties;
    private final ObjectProvider<JdbcTemplate> jdbcTemplateProvider;
    private final ObjectProvider<WakerLlmModelFactory> modelFactoryProvider;

    public WakerStartupConfigValidator(
            Environment environment,
            AuthProperties authProperties,
            WakerRuntimeProperties runtimeProperties,
            ObjectProvider<JdbcTemplate> jdbcTemplateProvider,
            ObjectProvider<WakerLlmModelFactory> modelFactoryProvider) {
        this.environment = environment;
        this.authProperties = authProperties;
        this.runtimeProperties = runtimeProperties;
        this.jdbcTemplateProvider = jdbcTemplateProvider;
        this.modelFactoryProvider = modelFactoryProvider;
    }

    @Override
    public void afterSingletonsInstantiated() {
        List<String> errors = new ArrayList<>();

        validateAuthConfiguration(errors);
        validateStorageConfiguration(errors);
        validateLlmConfiguration(errors);

        if (!errors.isEmpty()) {
            StringBuilder message = new StringBuilder("Waker startup configuration check failed:\n");
            for (int i = 0; i < errors.size(); i++) {
                message.append("  ")
                        .append(i + 1)
                        .append(". ")
                        .append(errors.get(i))
                        .append('\n');
            }
            throw new IllegalStateException(message.toString().trim());
        }
    }

    private void validateAuthConfiguration(List<String> errors) {
        if (!authProperties.isEnabled()) {
            return;
        }
        String secret = authProperties.jwtSecret();
        if (isExamplePlaceholder(secret)) {
            errors.add("AUTH_JWT_SECRET still contains the unedited .env.example placeholder ('"
                    + secret
                    + "'). Generate a random secret of at least 32 bytes (e.g. `openssl rand -hex 32`).");
            return;
        }
        if (secret == null || secret.getBytes(StandardCharsets.UTF_8).length < MIN_JWT_SECRET_BYTES) {
            errors.add("AUTH_JWT_SECRET must be at least 32 UTF-8 bytes when AUTH_ENABLED=true.");
            return;
        }
        if (isKnownInsecureDefault(secret)) {
            if (isProductionDatabaseActive()) {
                errors.add(
                        "AUTH_JWT_SECRET is using a known public development default. "
                                + "Set a strong random secret in .env (e.g. `openssl rand -hex 32`) for persistent deployments.");
            } else {
                log.warn("AUTH_JWT_SECRET is using the local development fallback secret; "
                        + "never expose this instance externally without setting AUTH_JWT_SECRET.");
            }
        }
    }

    private void validateStorageConfiguration(List<String> errors) {
        if (jdbcTemplateProvider.getIfAvailable() == null) {
            return;
        }
        String dbPassword = environment.getProperty("spring.datasource.password");
        if (isExamplePlaceholder(dbPassword)) {
            errors.add("DB_PASSWORD still contains the unedited .env.example placeholder. "
                    + "Set a real PostgreSQL password in .env or switch to WAKER_STORAGE_MODE=memory for local runs.");
            return;
        }
        if (isProductionDatabaseActive() && isKnownInsecureDefault(dbPassword)) {
            errors.add("DB_PASSWORD is using a known public default ('"
                    + dbPassword
                    + "'). Set a strong PostgreSQL password in .env.");
        }
    }

    private boolean isProductionDatabaseActive() {
        if (jdbcTemplateProvider.getIfAvailable() == null) {
            return false;
        }
        String url = environment.getProperty("spring.datasource.url", "");
        return !url.trim().toLowerCase(Locale.ROOT).startsWith("jdbc:h2:");
    }

    public static boolean isKnownInsecureDefault(String value) {
        if (value == null) {
            return false;
        }
        return KNOWN_INSECURE_DEFAULTS.contains(value.trim().toLowerCase(Locale.ROOT));
    }

    private void validateLlmConfiguration(List<String> errors) {
        WakerRuntimeProperties.LlmProperties llm = runtimeProperties.llm();
        if (llm.isMockEnabled()) {
            log.warn("Waker LLM Mock/Demo mode is ENABLED (LLM_MOCK_ENABLED=true). "
                    + "Responses and proactive digests are simulated locally without calling an external LLM.");
            return;
        }

        WakerLlmModelFactory modelFactory = modelFactoryProvider.getIfAvailable();
        if (modelFactory != null && !(modelFactory instanceof DefaultWakerLlmModelFactory)) {
            // Custom / test model factory supplied; skip external HTTP gateway checks.
            return;
        }

        String baseUrl = llm.baseUrl();
        if (!isValidHttpUrl(baseUrl)) {
            errors.add("LLM_BASE_URL ('"
                    + baseUrl
                    + "') must be a valid http:// or https:// OpenAI-compatible gateway URL.");
        }

        String apiKey = llm.apiKey();
        if (isExamplePlaceholder(apiKey)) {
            errors.add(
                    "LLM_API_KEY still contains the unedited .env.example placeholder. "
                            + "Provide a valid OpenAI-compatible API key in .env, or set LLM_MOCK_ENABLED=true to run in demo mode.");
            return;
        }

        if (apiKey == null || apiKey.isBlank()) {
            if (llm.isRequireApiKey()) {
                errors.add("LLM_API_KEY is empty while LLM_REQUIRE_API_KEY=true and LLM_MOCK_ENABLED=false. "
                        + "Set LLM_API_KEY in .env, enable demo mode with LLM_MOCK_ENABLED=true, "
                        + "or set LLM_REQUIRE_API_KEY=false for keyless local endpoints (e.g. Ollama).");
            } else {
                log.warn(
                        "LLM_API_KEY is empty (baseUrl={}). If you do not have an LLM gateway running locally, "
                                + "set LLM_MOCK_ENABLED=true in .env to preview Waker in demo mode.",
                        baseUrl);
            }
        }
    }

    public static boolean isExamplePlaceholder(String value) {
        if (value == null) {
            return false;
        }
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        return normalized.startsWith(EXAMPLE_PLACEHOLDER_PREFIX);
    }

    public static boolean isValidHttpUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return false;
        }
        try {
            URI uri = URI.create(rawUrl.trim());
            String scheme = uri.getScheme();
            return ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                    && uri.getHost() != null
                    && !uri.getHost().isBlank();
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }
}
