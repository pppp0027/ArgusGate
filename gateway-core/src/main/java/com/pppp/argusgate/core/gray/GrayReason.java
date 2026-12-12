package com.pppp.argusgate.core.gray;

import java.util.Locale;

/** Low-cardinality reason for a gray decision or fallback. */
public enum GrayReason {
    BUCKET,
    KEY_MISSING,
    KEY_INVALID,
    HEADER_MULTIPLE,
    HEADER_TOO_LONG,
    IDENTITY_MISSING,
    CANDIDATE_UNAVAILABLE,
    CANDIDATE_EXHAUSTED,
    BASELINE_UNAVAILABLE;

    public String logValue() {
        return name().toLowerCase(Locale.ROOT);
    }
}
