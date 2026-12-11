package com.waker.common.error;

/**
 * Structured domain and HTTP error codes across Waker modules.
 */
public enum ErrorCode {
    INVALID_ARGUMENT("INVALID_ARGUMENT", 400, false, "Invalid request argument"),
    PATH_TRAVERSAL_DENIED("PATH_TRAVERSAL_DENIED", 400, false, "Path traversal attempt denied"),
    UNAUTHORIZED("UNAUTHORIZED", 401, false, "Authentication required"),
    FORBIDDEN("FORBIDDEN", 403, false, "Permission denied"),
    NOT_FOUND("NOT_FOUND", 404, false, "Requested resource not found"),
    CONFLICT("CONFLICT", 409, false, "Resource state conflict"),
    RATE_LIMITED("RATE_LIMITED", 429, true, "Too many requests"),
    GRAPH_MAX_STEPS_EXCEEDED("GRAPH_MAX_STEPS_EXCEEDED", 422, false, "Graph execution exceeded maximum steps"),
    GRAPH_LOOP_DETECTED("GRAPH_LOOP_DETECTED", 422, false, "Repeated tool call loop detected"),
    GRAPH_INVALID_DEFINITION("GRAPH_INVALID_DEFINITION", 500, false, "Invalid state graph definition"),
    GRAPH_EXECUTION_CANCELLED("GRAPH_EXECUTION_CANCELLED", 499, false, "Graph execution was cancelled"),
    TOOL_APPROVAL_REQUIRED("TOOL_APPROVAL_REQUIRED", 202, false, "Human approval required before tool execution"),
    UPSTREAM_LLM_ERROR("UPSTREAM_LLM_ERROR", 502, true, "Upstream LLM service error"),
    UPSTREAM_ERROR("UPSTREAM_ERROR", 502, true, "Upstream service error"),
    SERVICE_UNAVAILABLE("SERVICE_UNAVAILABLE", 503, true, "Service is not configured or temporarily unavailable"),
    UPSTREAM_TIMEOUT("UPSTREAM_TIMEOUT", 504, true, "Upstream service timed out"),
    SANDBOX_TIMEOUT("SANDBOX_TIMEOUT", 504, true, "Sandbox command execution timed out"),
    SANDBOX_EXECUTION_ERROR("SANDBOX_EXECUTION_ERROR", 500, false, "Sandbox execution failed"),
    STORAGE_ERROR("STORAGE_ERROR", 500, true, "Persistent storage operation failed"),
    SERIALIZATION_ERROR("SERIALIZATION_ERROR", 500, false, "JSON serialization or deserialization failed"),
    NOT_IMPLEMENTED("NOT_IMPLEMENTED", 501, false, "Feature not yet implemented"),
    INTERNAL_ERROR("INTERNAL_ERROR", 500, false, "Internal server error");

    private final String code;
    private final int httpStatus;
    private final boolean retryable;
    private final String defaultMessage;

    ErrorCode(String code, int httpStatus, boolean retryable, String defaultMessage) {
        this.code = code;
        this.httpStatus = httpStatus;
        this.retryable = retryable;
        this.defaultMessage = defaultMessage;
    }

    public String code() {
        return code;
    }

    public int httpStatus() {
        return httpStatus;
    }

    public boolean retryable() {
        return retryable;
    }

    public String defaultMessage() {
        return defaultMessage;
    }
}
