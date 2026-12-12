package com.waker.storage.run;

import com.fasterxml.jackson.core.type.TypeReference;
import com.waker.common.json.JsonUtils;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Typed view over {@code runs.token_usage_json}.
 */
public record RunTokenUsage(
        long inputTokens,
        long outputTokens,
        long cachedTokens,
        long totalTokens,
        boolean estimated,
        long lastContextTokens,
        int llmCalls) {

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    public static RunTokenUsage empty() {
        return new RunTokenUsage(0L, 0L, 0L, 0L, false, 0L, 0);
    }

    public static RunTokenUsage of(
            long inputTokens,
            long outputTokens,
            long cachedTokens,
            long totalTokens,
            boolean estimated,
            long lastContextTokens,
            int llmCalls) {
        long safeInput = Math.max(0L, inputTokens);
        long safeOutput = Math.max(0L, outputTokens);
        long safeCached = Math.max(0L, Math.min(cachedTokens, safeInput > 0 ? safeInput : cachedTokens));
        long safeTotal = totalTokens > 0 ? totalTokens : safeInput + safeOutput;
        long safeContext = Math.max(0L, lastContextTokens > 0 ? lastContextTokens : safeInput);
        int safeCalls = Math.max(0, llmCalls);
        return new RunTokenUsage(safeInput, safeOutput, safeCached, safeTotal, estimated, safeContext, safeCalls);
    }

    public String toJson() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("input_tokens", inputTokens);
        map.put("output_tokens", outputTokens);
        map.put("cached_tokens", cachedTokens);
        map.put("total_tokens", totalTokens);
        map.put("estimated", estimated);
        map.put("last_context_tokens", lastContextTokens);
        map.put("llm_calls", llmCalls);
        return JsonUtils.toJson(map);
    }

    public static RunTokenUsage parse(String json) {
        if (json == null || json.isBlank()) {
            return empty();
        }
        try {
            Map<String, Object> raw = JsonUtils.fromJson(json, MAP_TYPE);
            if (raw == null || raw.isEmpty()) {
                return empty();
            }
            long input = readLong(raw, "input_tokens", "prompt_tokens");
            long output = readLong(raw, "output_tokens", "completion_tokens");
            long cached = readLong(raw, "cached_tokens", "cache_read_input_tokens");
            long total = readLong(raw, "total_tokens");
            boolean estimated = readBoolean(raw.get("estimated"));
            long lastContext = readLong(raw, "last_context_tokens", "context_tokens");
            int llmCalls = (int) Math.min(Integer.MAX_VALUE, readLong(raw, "llm_calls"));
            return of(input, output, cached, total, estimated, lastContext, llmCalls);
        } catch (Exception ignored) {
            return empty();
        }
    }

    private static long readLong(Map<String, Object> map, String... keys) {
        for (String key : keys) {
            Object raw = map.get(key);
            if (raw instanceof Number n) {
                return Math.max(0L, n.longValue());
            }
            if (raw instanceof String s && !s.isBlank()) {
                try {
                    return Math.max(0L, Long.parseLong(s.trim()));
                } catch (NumberFormatException ignored) {
                    // continue
                }
            }
        }
        return 0L;
    }

    private static boolean readBoolean(Object raw) {
        if (raw instanceof Boolean b) {
            return b;
        }
        if (raw instanceof String s) {
            return "true".equalsIgnoreCase(s.trim()) || "1".equals(s.trim());
        }
        if (raw instanceof Number n) {
            return n.intValue() != 0;
        }
        return false;
    }
}
