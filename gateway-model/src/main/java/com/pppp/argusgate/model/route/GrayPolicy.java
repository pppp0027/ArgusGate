package com.pppp.argusgate.model.route;

import java.util.regex.Pattern;

/**
 * Immutable gray-routing policy declared on a route. Version names are configuration values, not
 * deployment identities; they are compared exactly and never trimmed or case-folded.
 */
public record GrayPolicy(String baselineVersion, String candidateVersion, int candidateBasisPoints,
                         GrayKey key, String headerName, GrayFallback fallback) {

    private static final Pattern HTTP_TOKEN = Pattern.compile("[!#$%&'*+.^_`|~0-9A-Za-z-]{1,64}");

    public GrayPolicy {
        baselineVersion = version(baselineVersion, "baseline-version");
        candidateVersion = version(candidateVersion, "candidate-version");
        if (baselineVersion.equals(candidateVersion)) {
            throw new IllegalArgumentException("gray.candidate-version must differ from baseline-version");
        }
        if (candidateBasisPoints < 0 || candidateBasisPoints > 10_000) {
            throw new IllegalArgumentException("gray.candidate-basis-points must be between 0 and 10000");
        }
        if (key == null) {
            throw new IllegalArgumentException("gray.key must be API_KEY_ID, OWNER or HEADER");
        }
        if (key == GrayKey.HEADER) {
            if (headerName == null) {
                throw new IllegalArgumentException("gray.header-name must be set when key is HEADER");
            }
            if ("X-Trace-Id".equalsIgnoreCase(headerName)) {
                throw new IllegalArgumentException("gray.header-name must not be the public trace identifier");
            }
            if (!HTTP_TOKEN.matcher(headerName).matches()) {
                throw new IllegalArgumentException(
                        "gray.header-name must be a valid HTTP token of 1-64 characters");
            }
        } else if (headerName != null) {
            throw new IllegalArgumentException("gray.header-name is only allowed when key is HEADER");
        }
        if (fallback == null) {
            fallback = GrayFallback.BASELINE;
        }
    }

    public GrayPolicy(String baselineVersion, String candidateVersion, int candidateBasisPoints,
                      GrayKey key, String headerName) {
        this(baselineVersion, candidateVersion, candidateBasisPoints, key, headerName, GrayFallback.BASELINE);
    }

    public GrayPolicy(String baselineVersion, String candidateVersion, int candidateBasisPoints, GrayKey key) {
        this(baselineVersion, candidateVersion, candidateBasisPoints, key, null, GrayFallback.BASELINE);
    }

    /** Shared by route validation and discovery metadata classification. */
    public static boolean validServiceVersion(String value) {
        return value != null && !value.isEmpty() && value.length() <= 128
                && value.codePoints().noneMatch(character -> Character.isWhitespace(character)
                || Character.isSpaceChar(character) || Character.isISOControl(character));
    }

    private static String version(String value, String field) {
        if (!validServiceVersion(value)) {
            throw new IllegalArgumentException(
                    "gray." + field + " must contain 1-128 characters without whitespace or controls");
        }
        return value;
    }
}
