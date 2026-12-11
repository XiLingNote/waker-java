package com.waker.common.error;

/**
 * Base runtime exception for Waker Java with structured error codes.
 */
public class WakerException extends RuntimeException {

    private final String code;

    public WakerException(String code, String message) {
        super(message);
        this.code = code;
    }

    public WakerException(String code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }

    public String code() {
        return code;
    }
}
