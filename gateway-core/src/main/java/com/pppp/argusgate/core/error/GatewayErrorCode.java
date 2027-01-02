package com.pppp.argusgate.core.error;

public enum GatewayErrorCode {
    BAD_REQUEST(400, "bad request"),
    INVALID_CAPABILITY(400, "invalid capability"),
    UNAUTHORIZED(401, "unauthorized"),
    FORBIDDEN(403, "forbidden"),
    ROUTE_NOT_FOUND(404, "route not found"),
    METHOD_NOT_ALLOWED(405, "method not allowed"),
    PAYLOAD_TOO_LARGE(413, "payload too large"),
    LLM_QUOTA_EXCEEDED(429, "token quota exceeded"),
    RATE_LIMITED(429, "rate limited"),
    BAD_GATEWAY(502, "bad gateway"),
    GATEWAY_TIMEOUT(504, "gateway timeout"),
    INTERNAL_ERROR(500, "internal server error"),
    CIRCUIT_OPEN(503, "circuit open"),
    SERVICE_UNAVAILABLE(503, "service unavailable"),
    RATE_LIMIT_UNAVAILABLE(503, "rate limit unavailable");

    private final int status;
    private final String message;

    GatewayErrorCode(int status, String message) {
        this.status = status;
        this.message = message;
    }

    public int status() { return status; }
    public String message() { return message; }
}
