package com.pppp.argusgate.center.api;

/** Safe error body; never contains configuration content, credentials or external messages. */
public record ApiError(String code, String message, String requestId, String field) {
}
