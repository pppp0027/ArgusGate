package com.pppp.argusgate.core.ratelimit;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Canonical rate-limit response headers. A fresh decision replaces any same-named header
 * case-insensitively instead of appending a second value.
 */
public final class RateLimitHeaders {

    private static final Set<String> NAMES = Set.of(
            "x-ratelimit-limit", "x-ratelimit-remaining", "x-ratelimit-reset");

    private RateLimitHeaders() {
    }

    public static void replaceIn(Map<String, List<String>> headers, Map<String, String> values) {
        if (values == null || values.isEmpty()) {
            return;
        }
        headers.keySet().removeIf(name -> NAMES.contains(name.toLowerCase(Locale.ROOT)));
        values.forEach((name, value) -> headers.put(name, List.of(value)));
    }
}
