package com.waker.server.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;

/**
 * Loads root {@code .env} automatically for local Spring Boot launches (lower precedence than OS environment
 * variables and CLI flags) and switches cleanly to zero-container in-memory storage when no external JDBC
 * database is configured or {@code WAKER_STORAGE_MODE=memory} is selected.
 */
public final class DotenvEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    public static final String DOTENV_PROPERTY_SOURCE_NAME = "wakerDotenv";
    public static final String STORAGE_MODE_PROPERTY_SOURCE_NAME = "wakerStorageModeOverrides";

    private static final Pattern VALID_KEY_PATTERN = Pattern.compile("^[A-Za-z_][A-Za-z0-9_.-]*$");

    private static final List<String> JDBC_AUTOCONFIG_EXCLUDES = List.of(
            "org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration",
            "org.springframework.boot.autoconfigure.jdbc.DataSourceTransactionManagerAutoConfiguration",
            "org.springframework.boot.autoconfigure.jdbc.JdbcTemplateAutoConfiguration",
            "org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration");

    private static final List<String> REDIS_AUTOCONFIG_EXCLUDES = List.of(
            "org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration",
            "org.springframework.boot.autoconfigure.data.redis.RedisRepositoriesAutoConfiguration");

    @Override
    public int getOrder() {
        return ConfigDataEnvironmentPostProcessor.ORDER + 1;
    }

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        if (isDotenvEnabled(environment)) {
            Path dotenvFile = resolveDotenvPath(environment);
            if (dotenvFile != null && Files.isRegularFile(dotenvFile)) {
                Map<String, Object> parsed = loadDotenvFile(dotenvFile);
                if (!parsed.isEmpty()) {
                    registerDotenvPropertySource(environment.getPropertySources(), parsed);
                }
            }
        }
        applyStorageModeExclusions(environment);
    }

    private static boolean isDotenvEnabled(ConfigurableEnvironment environment) {
        String explicit = firstNonBlank(
                environment.getProperty("waker.dotenv.enabled"), environment.getProperty("WAKER_DOTENV_ENABLED"));
        if (explicit != null) {
            return Boolean.parseBoolean(explicit.trim());
        }
        return true;
    }

    private static Path resolveDotenvPath(ConfigurableEnvironment environment) {
        String explicitPath = firstNonBlank(
                environment.getProperty("waker.dotenv.path"), environment.getProperty("WAKER_DOTENV_PATH"));
        if (explicitPath != null) {
            return Path.of(explicitPath.trim()).toAbsolutePath().normalize();
        }
        if (isTestEnvironment(environment)) {
            return null;
        }
        for (String candidate : List.of(".env", "../.env")) {
            Path path = Path.of(candidate).toAbsolutePath().normalize();
            if (Files.isRegularFile(path)) {
                return path;
            }
        }
        return null;
    }

    private static boolean isTestEnvironment(ConfigurableEnvironment environment) {
        Set<String> profiles = new LinkedHashSet<>(Arrays.asList(environment.getActiveProfiles()));
        if (profiles.contains("test")) {
            return true;
        }
        MutablePropertySources sources = environment.getPropertySources();
        if (sources.contains("Inlined Test Properties")) {
            return true;
        }
        for (StackTraceElement frame : Thread.currentThread().getStackTrace()) {
            String className = frame.getClassName();
            if (className.startsWith("org.junit.")
                    || className.startsWith("org.springframework.boot.test.")
                    || className.startsWith("org.apache.maven.surefire.")) {
                return true;
            }
        }
        return false;
    }

    public static Map<String, Object> loadDotenvFile(Path path) {
        try {
            List<String> lines = Files.readAllLines(path, StandardCharsets.UTF_8);
            return parseDotenvLines(lines);
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to read .env file at " + path + ": " + ex.getMessage(), ex);
        }
    }

    public static Map<String, Object> parseDotenvLines(List<String> lines) {
        if (lines == null || lines.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> entries = new LinkedHashMap<>();
        for (int i = 0; i < lines.size(); i++) {
            String rawLine = lines.get(i);
            if (rawLine == null) {
                continue;
            }
            if (i == 0 && !rawLine.isEmpty() && rawLine.charAt(0) == '\uFEFF') {
                rawLine = rawLine.substring(1);
            }
            String trimmed = rawLine.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            if (trimmed.startsWith("export ") && trimmed.length() > 7) {
                trimmed = trimmed.substring(7).trim();
            }
            int eqIdx = trimmed.indexOf('=');
            if (eqIdx <= 0) {
                continue;
            }
            String key = trimmed.substring(0, eqIdx).trim();
            if (!VALID_KEY_PATTERN.matcher(key).matches()) {
                continue;
            }
            String rawValue = trimmed.substring(eqIdx + 1).trim();
            entries.put(key, parseValue(rawValue));
        }
        return Collections.unmodifiableMap(entries);
    }

    private static String parseValue(String rawValue) {
        if (rawValue.isEmpty()) {
            return "";
        }
        if (rawValue.length() >= 2 && rawValue.startsWith("'") && rawValue.endsWith("'")) {
            return rawValue.substring(1, rawValue.length() - 1);
        }
        if (rawValue.length() >= 2 && rawValue.startsWith("\"") && isClosingDoubleQuote(rawValue)) {
            return unescapeDoubleQuoted(rawValue.substring(1, rawValue.length() - 1));
        }
        return stripInlineComment(rawValue).trim();
    }

    private static boolean isClosingDoubleQuote(String value) {
        if (!value.endsWith("\"")) {
            return false;
        }
        int backslashes = 0;
        for (int i = value.length() - 2; i >= 1 && value.charAt(i) == '\\'; i--) {
            backslashes++;
        }
        return (backslashes % 2) == 0;
    }

    private static String unescapeDoubleQuoted(String body) {
        StringBuilder sb = new StringBuilder(body.length());
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (c == '\\' && i + 1 < body.length()) {
                char next = body.charAt(++i);
                switch (next) {
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case '"' -> sb.append('"');
                    case '\\' -> sb.append('\\');
                    default -> {
                        sb.append('\\');
                        sb.append(next);
                    }
                }
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String stripInlineComment(String rawValue) {
        for (int i = 1; i < rawValue.length(); i++) {
            if (rawValue.charAt(i) == '#' && Character.isWhitespace(rawValue.charAt(i - 1))) {
                return rawValue.substring(0, i - 1);
            }
        }
        return rawValue;
    }

    private static void registerDotenvPropertySource(
            MutablePropertySources propertySources, Map<String, Object> entries) {
        MapPropertySource source = new MapPropertySource(DOTENV_PROPERTY_SOURCE_NAME, new LinkedHashMap<>(entries));
        if (propertySources.contains(DOTENV_PROPERTY_SOURCE_NAME)) {
            propertySources.replace(DOTENV_PROPERTY_SOURCE_NAME, source);
        } else if (propertySources.contains(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME)) {
            propertySources.addAfter(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, source);
        } else {
            propertySources.addLast(source);
        }
    }

    private static void applyStorageModeExclusions(ConfigurableEnvironment environment) {
        String configuredMode = firstNonBlank(
                environment.getProperty("waker.storage.mode"), environment.getProperty("WAKER_STORAGE_MODE"));
        String normalizedMode =
                configuredMode == null ? "auto" : configuredMode.trim().toLowerCase(Locale.ROOT);

        boolean useMemoryStorage =
                switch (normalizedMode) {
                    case "memory", "in-memory", "inmemory", "none" -> true;
                    case "jdbc", "postgres", "postgresql" -> false;
                    case "auto" -> shouldDefaultToMemoryStorage(environment);
                    default -> throw new IllegalArgumentException(
                            "Unsupported waker.storage.mode / WAKER_STORAGE_MODE: '"
                                    + configuredMode
                                    + "' (expected: memory, jdbc, or auto)");
                };

        String stateStoreType = firstNonBlank(
                environment.getProperty("waker.runtime.state-store.type"),
                environment.getProperty("WAKER_STATE_STORE_TYPE"));
        boolean useRedisStateStore = stateStoreType != null && "redis".equalsIgnoreCase(stateStoreType.trim());

        Map<String, Object> overrides = new LinkedHashMap<>();
        overrides.put("waker.storage.effective-mode", useMemoryStorage ? "memory" : "jdbc");

        Set<String> excludes = collectExistingExcludes(environment);
        boolean modifiedExcludes = false;
        if (useMemoryStorage) {
            overrides.put("spring.flyway.enabled", "false");
            for (String cls : JDBC_AUTOCONFIG_EXCLUDES) {
                if (excludes.add(cls)) {
                    modifiedExcludes = true;
                }
            }
        }
        if (useMemoryStorage && !useRedisStateStore) {
            for (String cls : REDIS_AUTOCONFIG_EXCLUDES) {
                if (excludes.add(cls)) {
                    modifiedExcludes = true;
                }
            }
        }
        if (modifiedExcludes) {
            overrides.put("spring.autoconfigure.exclude", String.join(",", excludes));
        }

        MutablePropertySources sources = environment.getPropertySources();
        MapPropertySource overrideSource = new MapPropertySource(STORAGE_MODE_PROPERTY_SOURCE_NAME, overrides);
        if (sources.contains(STORAGE_MODE_PROPERTY_SOURCE_NAME)) {
            sources.replace(STORAGE_MODE_PROPERTY_SOURCE_NAME, overrideSource);
        } else {
            sources.addFirst(overrideSource);
        }
    }

    private static boolean shouldDefaultToMemoryStorage(ConfigurableEnvironment environment) {
        Set<String> profiles = new LinkedHashSet<>(Arrays.asList(environment.getActiveProfiles()));
        if (profiles.contains("local") || profiles.contains("memory")) {
            return true;
        }
        String explicitDbUrl = findExplicitHighPriorityProperty(
                environment.getPropertySources(), "spring.datasource.url", "SPRING_DATASOURCE_URL", "DB_URL");
        if (explicitDbUrl == null) {
            return true;
        }
        String normalized = explicitDbUrl.trim().toLowerCase(Locale.ROOT);
        return normalized.isEmpty() || "memory".equals(normalized) || "none".equals(normalized);
    }

    private static String findExplicitHighPriorityProperty(MutablePropertySources sources, String... keys) {
        for (PropertySource<?> source : sources) {
            String name = source.getName();
            if (name != null && name.startsWith("Config resource ")) {
                continue;
            }
            for (String key : keys) {
                Object val = source.getProperty(key);
                if (val != null) {
                    String text = val.toString().trim();
                    if (!text.isEmpty()) {
                        return text;
                    }
                }
            }
        }
        return null;
    }

    private static Set<String> collectExistingExcludes(ConfigurableEnvironment environment) {
        Set<String> excludes = new LinkedHashSet<>();
        String csv = environment.getProperty("spring.autoconfigure.exclude");
        if (csv != null && !csv.isBlank()) {
            for (String part : csv.split(",")) {
                String trimmed = part.trim();
                if (!trimmed.isEmpty()) {
                    excludes.add(trimmed);
                }
            }
        }
        for (int i = 0; i < 32; i++) {
            String indexed = environment.getProperty("spring.autoconfigure.exclude[" + i + "]");
            if (indexed == null) {
                break;
            }
            String trimmed = indexed.trim();
            if (!trimmed.isEmpty()) {
                excludes.add(trimmed);
            }
        }
        return excludes;
    }

    private static String firstNonBlank(String first, String second) {
        if (first != null && !first.isBlank()) {
            return first;
        }
        if (second != null && !second.isBlank()) {
            return second;
        }
        return null;
    }
}
