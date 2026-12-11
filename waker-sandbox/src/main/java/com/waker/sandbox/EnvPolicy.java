package com.waker.sandbox;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Filters host and user-supplied environment variables so secrets never leak into sandbox containers
 * and dangerous loader/shell injection variables cannot be overridden.
 */
public final class EnvPolicy {

    private static final Set<String> SAFE_HOST_VARS = Set.of("LANG", "LC_ALL", "TZ", "TERM");

    private static final Set<String> PROTECTED_SYSTEM_VARS = Set.of(
            "PATH",
            "LD_PRELOAD",
            "LD_LIBRARY_PATH",
            "DYLD_INSERT_LIBRARIES",
            "DYLD_LIBRARY_PATH",
            "BASH_ENV",
            "ENV",
            "IFS",
            "CDPATH");

    private static final List<String> SENSITIVE_PATTERNS = List.of(
            "KEY",
            "SECRET",
            "TOKEN",
            "PASSWORD",
            "PASSWD",
            "CREDENTIAL",
            "AUTH",
            "COOKIE",
            "PRIVATE",
            "JWT",
            "DSN",
            "DATABASE_URL",
            "DB_PASS",
            "BEARER",
            "SIGNING_",
            "ACCESS_",
            "AWS_",
            "OPENAI_",
            "GEMINI_",
            "ANTHROPIC_",
            "LITELLM_",
            "DINGTALK_",
            "WECHAT_");

    private EnvPolicy() {}

    public static boolean isSensitiveKey(String key) {
        if (key == null || key.isBlank()) {
            return true;
        }
        String upper = key.trim().toUpperCase(Locale.ROOT);
        if (PROTECTED_SYSTEM_VARS.contains(upper)) {
            return true;
        }
        for (String pattern : SENSITIVE_PATTERNS) {
            if (upper.contains(pattern)) {
                return true;
            }
        }
        return false;
    }

    public static Map<String, String> sanitize(Map<String, String> hostEnv, Map<String, String> requestedEnv) {
        Map<String, String> result = new LinkedHashMap<>();
        result.put("PATH", "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin");
        result.put("LANG", "C.UTF-8");
        result.put("WAKER_SANDBOX", "1");

        if (hostEnv != null) {
            for (String safeKey : SAFE_HOST_VARS) {
                String value = hostEnv.get(safeKey);
                if (value != null && !value.isBlank()) {
                    result.put(safeKey, value);
                }
            }
        }

        if (requestedEnv != null) {
            for (Map.Entry<String, String> entry : requestedEnv.entrySet()) {
                String key = entry.getKey();
                String value = entry.getValue();
                if (key == null || value == null || isSensitiveKey(key)) {
                    continue;
                }
                result.put(key.trim(), value);
            }
        }
        return Collections.unmodifiableMap(result);
    }
}
