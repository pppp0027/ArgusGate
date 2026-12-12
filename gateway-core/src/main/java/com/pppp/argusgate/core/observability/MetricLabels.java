package com.pppp.argusgate.core.observability;

import java.util.Locale;
import java.util.Set;

/** The only metric labels accepted by this project; values are frozen in docs/observability.md. */
public final class MetricLabels {

    private static final Set<String> METHODS = Set.of(
            "GET", "HEAD", "POST", "PUT", "DELETE", "PATCH", "OPTIONS", "CONNECT", "TRACE");
    private static final int MAX_LABEL_LENGTH = 128;

    private MetricLabels() {
    }

    public static String method(String rawMethod) {
        if (rawMethod == null) {
            return "OTHER";
        }
        String method = rawMethod.toUpperCase(Locale.ROOT);
        return METHODS.contains(method) ? method : "OTHER";
    }

    /** Blank route IDs mean no route matched; never reuse this fallback for other label kinds. */
    public static String route(String routeId) {
        return normalize(routeId, "unmatched");
    }

    /** Raw service names are validated before reaching metrics; a blank value is defensive only. */
    public static String service(String serviceName) {
        return normalize(serviceName, "unknown");
    }

    /** Gray cohorts are a fixed three-value vocabulary, never a version name or split key. */
    public static String cohort(String cohort) {
        if ("baseline".equals(cohort) || "candidate".equals(cohort)) {
            return cohort;
        }
        return "none";
    }

    private static String normalize(String value, String fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        String sanitized = value.replaceAll("[^A-Za-z0-9._-]", "_");
        return sanitized.length() > MAX_LABEL_LENGTH
                ? sanitized.substring(0, MAX_LABEL_LENGTH) : sanitized;
    }
}
