package com.waker.common.error;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Base runtime exception for Waker Java with structured {@link ErrorCode} metadata and backward-compatible string codes.
 */
public class WakerException extends RuntimeException {

    private final ErrorCode errorCode;
    private final String code;
    private final Map<String, Object> details;

    public WakerException(String code, String message) {
        this(code, message, null);
    }

    public WakerException(String code, String message, Throwable cause) {
        super(message, cause);
        this.errorCode = resolveErrorCode(code);
        this.code = (code == null || code.isBlank()) ? this.errorCode.code() : code;
        this.details = Map.of();
    }

    public WakerException(ErrorCode errorCode) {
        this(
                errorCode,
                Objects.requireNonNull(errorCode, "errorCode must not be null").defaultMessage(),
                Map.of(),
                null);
    }

    public WakerException(ErrorCode errorCode, String message) {
        this(errorCode, message, Map.of(), null);
    }

    public WakerException(ErrorCode errorCode, String message, Throwable cause) {
        this(errorCode, message, Map.of(), cause);
    }

    public WakerException(ErrorCode errorCode, String message, Map<String, Object> details, Throwable cause) {
        super(
                message == null || message.isBlank()
                        ? Objects.requireNonNull(errorCode, "errorCode must not be null")
                                .defaultMessage()
                        : message,
                cause);
        this.errorCode = Objects.requireNonNull(errorCode, "errorCode must not be null");
        this.code = errorCode.code();
        if (details == null || details.isEmpty()) {
            this.details = Map.of();
        } else {
            this.details = Collections.unmodifiableMap(new LinkedHashMap<>(details));
        }
    }

    public String code() {
        return code;
    }

    public ErrorCode errorCode() {
        return errorCode;
    }

    public int httpStatus() {
        return errorCode.httpStatus();
    }

    public boolean retryable() {
        return errorCode.retryable();
    }

    public Map<String, Object> details() {
        return details;
    }

    public static WakerException invalidArgument(String message) {
        return new WakerException(ErrorCode.INVALID_ARGUMENT, message);
    }

    public static WakerException unauthorized(String message) {
        return new WakerException(ErrorCode.UNAUTHORIZED, message);
    }

    public static WakerException forbidden(String message) {
        return new WakerException(ErrorCode.FORBIDDEN, message);
    }

    public static WakerException notFound(String message) {
        return new WakerException(ErrorCode.NOT_FOUND, message);
    }

    public static WakerException conflict(String message) {
        return new WakerException(ErrorCode.CONFLICT, message);
    }

    public static WakerException notImplemented(String feature) {
        return new WakerException(ErrorCode.NOT_IMPLEMENTED, "Not implemented: " + feature);
    }

    private static ErrorCode resolveErrorCode(String code) {
        if (code == null || code.isBlank()) {
            return ErrorCode.INTERNAL_ERROR;
        }
        for (ErrorCode candidate : ErrorCode.values()) {
            if (candidate.code().equals(code)) {
                return candidate;
            }
        }
        if (code.contains("PATH_TRAVERSAL")) {
            return ErrorCode.PATH_TRAVERSAL_DENIED;
        }
        if (code.endsWith("_NOT_FOUND")) {
            return ErrorCode.NOT_FOUND;
        }
        if (code.endsWith("_DISABLED")) {
            return ErrorCode.FORBIDDEN;
        }
        if (code.endsWith("_DEFERRED")) {
            return ErrorCode.RATE_LIMITED;
        }
        if (code.endsWith("_TIMEOUT")) {
            return ErrorCode.UPSTREAM_TIMEOUT;
        }
        return ErrorCode.INTERNAL_ERROR;
    }
}
