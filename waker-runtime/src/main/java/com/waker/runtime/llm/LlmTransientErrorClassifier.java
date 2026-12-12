package com.waker.runtime.llm;

import com.waker.common.error.WakerException;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.model.ModelHttpException;
import io.agentscope.extensions.model.openai.exception.OpenAIException;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import reactor.core.Exceptions;

/**
 * Classifies transient upstream LLM errors (including HTTP-200 SSE streaming errors that AgentScope's OpenAIClient
 * maps to HTTP 400 when LiteLLM omits a numeric status code) so they are retried and eligible for model fallback.
 */
public final class LlmTransientErrorClassifier {

    private static final int MAX_CAUSE_DEPTH = 8;

    private static final Set<Integer> NON_RETRYABLE_HTTP_STATUSES = Set.of(401, 403, 404, 405, 409, 413, 422);

    private static final Set<String> RETRYABLE_ERROR_CODES = Set.of(
            "429",
            "500",
            "502",
            "503",
            "504",
            "unavailable",
            "service_unavailable",
            "overloaded",
            "overloaded_error",
            "resource_exhausted",
            "rate_limit_exceeded",
            "too_many_requests",
            "internal_error",
            "internal_server_error",
            "server_error",
            "bad_gateway",
            "gateway_timeout",
            "timeout",
            "request_timeout");

    private static final List<String> NON_RETRYABLE_MESSAGE_MARKERS = List.of(
            "invalid_api_key",
            "invalid api key",
            "incorrect api key",
            "authentication_error",
            "authenticationerror",
            "permission_denied",
            "permissionerror",
            "context_length_exceeded",
            "maximum context length",
            "model_not_found",
            "does not exist");

    private static final List<String> TRANSIENT_MESSAGE_MARKERS = List.of(
            "serviceunavailableerror",
            "service_unavailable",
            "service unavailable",
            "currently experiencing high demand",
            "high demand",
            "temporarily unavailable",
            "server is overloaded",
            "model is overloaded",
            "overloaded_error",
            "capacity_exceeded",
            "capacity exceeded",
            "resource_exhausted",
            "resource exhausted",
            "too many requests",
            "rate_limit_exceeded",
            "rate limit exceeded",
            "ratelimiterror",
            "badgatewayerror",
            "502 bad gateway",
            "503 service unavailable",
            "504 gateway",
            "gateway timeout",
            "internalservererror",
            "apiconnectionerror",
            "connection reset",
            "connection refused",
            "broken pipe",
            "premature close",
            "unexpected eof",
            "- unavailable -",
            "\"status\":\"unavailable\"",
            "\"status\": \"unavailable\"",
            "\"code\":503",
            "\"code\": 503");

    private static final List<String> UPSTREAM_UNAVAILABLE_CONTEXT_MARKERS = List.of(
            "vertex_ai", "litellm.", "try again later", "spikes in demand", "status_code=503", "http 503", "503");

    private LlmTransientErrorClassifier() {}

    /**
     * Determines whether an upstream LLM failure is transient and safe to retry (before visible content is emitted).
     */
    public static boolean isRetryable(Throwable error) {
        if (error == null) {
            return false;
        }
        if (isExplicitlyNonRetryable(error)) {
            return false;
        }
        if (ExecutionConfig.RETRYABLE_ERRORS.test(error)) {
            return true;
        }

        Throwable cursor = error;
        for (int depth = 0; cursor != null && depth < MAX_CAUSE_DEPTH; depth++) {
            if (isTransientNode(cursor)) {
                return true;
            }
            Throwable next = cursor.getCause();
            if (next == cursor) {
                break;
            }
            cursor = next;
        }
        return false;
    }

    /**
     * Unwraps Reactor's {@code RetryExhaustedException} so downstream callers and UI error handlers see the real
     * upstream failure instead of a generic {@code Retries exhausted} wrapper.
     */
    public static Throwable unwrapRetryExhausted(Throwable error) {
        Throwable cursor = error;
        for (int depth = 0; cursor != null && depth < 4; depth++) {
            if (Exceptions.isRetryExhausted(cursor) && cursor.getCause() != null && cursor.getCause() != cursor) {
                cursor = cursor.getCause();
            } else {
                break;
            }
        }
        return cursor;
    }

    /**
     * Returns {@code true} when the error indicates an unknown or missing model (e.g. HTTP 404 or model_not_found),
     * used to skip misconfigured fallback targets without masking the original transient failure.
     */
    public static boolean isModelNotFound(Throwable error) {
        Throwable cursor = error;
        for (int depth = 0; cursor != null && depth < MAX_CAUSE_DEPTH; depth++) {
            if (cursor instanceof ModelHttpException httpEx) {
                Integer status = httpEx.getStatusCode();
                if (status != null && status == 404) {
                    return true;
                }
            }
            if (cursor instanceof OpenAIException openAiEx) {
                String code = normalize(openAiEx.getErrorCode());
                if ("model_not_found".equals(code) || "not_found".equals(code)) {
                    return true;
                }
            }
            String text = extractLowercaseText(cursor);
            if (text.contains("model_not_found")
                    || text.contains("model not found")
                    || text.contains("notfounderror")
                    || text.contains("does not exist")) {
                return true;
            }
            Throwable next = cursor.getCause();
            if (next == cursor) {
                break;
            }
            cursor = next;
        }
        return false;
    }

    private static boolean isExplicitlyNonRetryable(Throwable error) {
        Throwable cursor = error;
        for (int depth = 0; cursor != null && depth < MAX_CAUSE_DEPTH; depth++) {
            if (cursor instanceof WakerException) {
                return true;
            }
            if (cursor instanceof ModelHttpException httpEx) {
                Integer status = httpEx.getStatusCode();
                if (status != null && NON_RETRYABLE_HTTP_STATUSES.contains(status)) {
                    return true;
                }
            }
            String text = extractLowercaseText(cursor);
            for (String marker : NON_RETRYABLE_MESSAGE_MARKERS) {
                if (text.contains(marker)) {
                    return true;
                }
            }
            Throwable next = cursor.getCause();
            if (next == cursor) {
                break;
            }
            cursor = next;
        }
        return false;
    }

    private static boolean isTransientNode(Throwable node) {
        if (node instanceof ModelHttpException httpEx) {
            Integer status = httpEx.getStatusCode();
            if (status != null && (status == 408 || status == 429 || (status >= 500 && status < 600))) {
                return true;
            }
        }
        if (node instanceof OpenAIException openAiEx) {
            String code = normalize(openAiEx.getErrorCode());
            if (!code.isEmpty() && RETRYABLE_ERROR_CODES.contains(code)) {
                return true;
            }
        }
        String text = extractLowercaseText(node);
        if (text.isEmpty()) {
            return false;
        }
        for (String marker : TRANSIENT_MESSAGE_MARKERS) {
            if (text.contains(marker)) {
                return true;
            }
        }
        if (text.contains("unavailable")) {
            for (String contextMarker : UPSTREAM_UNAVAILABLE_CONTEXT_MARKERS) {
                if (text.contains(contextMarker)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String extractLowercaseText(Throwable node) {
        StringBuilder sb = new StringBuilder();
        if (node.getMessage() != null && !node.getMessage().isBlank()) {
            sb.append(node.getMessage());
        }
        if (node instanceof OpenAIException openAiEx) {
            if (openAiEx.getErrorCode() != null && !openAiEx.getErrorCode().isBlank()) {
                if (!sb.isEmpty()) {
                    sb.append(' ');
                }
                sb.append(openAiEx.getErrorCode());
            }
            if (openAiEx.getResponseBody() != null
                    && !openAiEx.getResponseBody().isBlank()) {
                if (!sb.isEmpty()) {
                    sb.append(' ');
                }
                sb.append(openAiEx.getResponseBody());
            }
        }
        return sb.toString().toLowerCase(Locale.ROOT);
    }

    private static String normalize(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }
}
