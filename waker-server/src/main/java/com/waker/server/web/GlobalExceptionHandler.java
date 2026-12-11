package com.waker.server.web;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.common.trace.TraceContext;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/**
 * Maps domain and validation exceptions in {@code com.waker.server} controllers into consistent JSON error responses.
 * Scoped to {@code com.waker.server} so AG-UI's own error responses remain untouched.
 */
@RestControllerAdvice(basePackages = "com.waker.server")
public final class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(WakerException.class)
    public ResponseEntity<Map<String, Object>> handleWakerException(WakerException ex) {
        ErrorCode code = ex.errorCode();
        if (code.httpStatus() >= 500) {
            log.error("Server error [{}]: {}", ex.code(), ex.getMessage(), ex);
        } else {
            log.warn("Client/domain error [{}]: {}", ex.code(), ex.getMessage());
        }
        return ResponseEntity.status(code.httpStatus()).body(errorBody(ex.code(), code, ex.getMessage()));
    }

    @ExceptionHandler({MethodArgumentNotValidException.class, HttpMessageNotReadableException.class})
    public ResponseEntity<Map<String, Object>> handleBadRequest(Exception ex) {
        log.warn("Malformed request payload: {}", ex.getMessage());
        return ResponseEntity.status(ErrorCode.INVALID_ARGUMENT.httpStatus())
                .body(errorBody(
                        ErrorCode.INVALID_ARGUMENT.code(), ErrorCode.INVALID_ARGUMENT, "Invalid request payload"));
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<Map<String, Object>> handleNotFound(NoResourceFoundException ex) {
        return ResponseEntity.status(ErrorCode.NOT_FOUND.httpStatus())
                .body(errorBody(ErrorCode.NOT_FOUND.code(), ErrorCode.NOT_FOUND, ErrorCode.NOT_FOUND.defaultMessage()));
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<Map<String, Object>> handleMethodNotAllowed(HttpRequestMethodNotSupportedException ex) {
        log.warn("Method not allowed: {}", ex.getMessage());
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED)
                .body(errorBody(ErrorCode.INVALID_ARGUMENT.code(), ErrorCode.INVALID_ARGUMENT, ex.getMessage()));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> handleUnexpected(Exception ex) {
        log.error("Unhandled server exception", ex);
        return ResponseEntity.status(ErrorCode.INTERNAL_ERROR.httpStatus())
                .body(errorBody(
                        ErrorCode.INTERNAL_ERROR.code(),
                        ErrorCode.INTERNAL_ERROR,
                        ErrorCode.INTERNAL_ERROR.defaultMessage()));
    }

    private Map<String, Object> errorBody(String errorCode, ErrorCode code, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", errorCode);
        body.put("message", message == null ? code.defaultMessage() : message);
        body.put("retryable", code.retryable());
        String traceId = TraceContext.current().traceId();
        if (traceId != null) {
            body.put("trace_id", traceId);
        }
        return body;
    }
}
