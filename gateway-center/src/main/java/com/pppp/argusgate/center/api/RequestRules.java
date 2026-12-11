package com.pppp.argusgate.center.api;

import java.util.UUID;

public final class RequestRules {

    private RequestRules() {
    }

    public static String changeReason(String value) {
        if (value == null) {
            throw ApiException.badRequest("$.changeReason");
        }
        String reason = value.trim();
        if (reason.isEmpty() || reason.length() > 200 || reason.chars().anyMatch(Character::isISOControl)) {
            throw ApiException.badRequest("$.changeReason");
        }
        return reason;
    }

    public static String requestId(String header) {
        if (header == null || header.isBlank()) {
            return UUID.randomUUID().toString();
        }
        String value = header.trim();
        if (value.length() > 64 || !value.matches("[A-Za-z0-9._:-]+")) {
            throw ApiException.badRequest("X-Request-Id");
        }
        return value;
    }

    public static int page(int value) {
        if (value < 0) {
            throw ApiException.badRequest("$.page");
        }
        return value;
    }

    public static long offset(int page, int size) {
        return (long) page(page) * size(size);
    }

    public static int size(int value) {
        if (value < 1 || value > 100) {
            throw ApiException.badRequest("$.size");
        }
        return value;
    }
}
