package com.pppp.argusgate.center.api;

import org.springframework.http.HttpStatus;

/** Safe API failure. Messages never contain configuration content, credentials or external errors. */
public final class ApiException extends RuntimeException {

    private final HttpStatus status;
    private final String code;
    private final String field;

    public ApiException(HttpStatus status, String code, String message, String field) {
        super(message);
        this.status = status;
        this.code = code;
        this.field = field;
    }

    public static ApiException badRequest(String field) {
        return new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "request is invalid", field);
    }

    public static ApiException validation(String field) {
        return new ApiException(HttpStatus.BAD_REQUEST, "CONFIG_VALIDATION_FAILED",
                "configuration validation failed", field);
    }

    public static ApiException notFound(String code) {
        return new ApiException(HttpStatus.NOT_FOUND, code, "resource not found", null);
    }

    public static ApiException conflict(String code, String message) {
        return new ApiException(HttpStatus.CONFLICT, code, message, null);
    }

    public static ApiException unauthorized() {
        return new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "unauthorized", null);
    }

    public static ApiException tooLarge() {
        return new ApiException(HttpStatus.PAYLOAD_TOO_LARGE, "PAYLOAD_TOO_LARGE", "request body is too large", null);
    }

    public static ApiException infrastructure() {
        return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "INFRASTRUCTURE_UNAVAILABLE",
                "service is temporarily unavailable", null);
    }

    public HttpStatus status() { return status; }
    public String code() { return code; }
    public String field() { return field; }
}
