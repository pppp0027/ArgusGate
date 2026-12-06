package com.pppp.argusgate.core.resilience;

import java.util.Locale;

/** Result category written to the access log for one logical request. */
public enum CircuitOutcome {
    NOT_APPLICABLE,
    SUCCESS,
    FAILURE,
    REJECTED,
    CANCELLED;

    public String logValue() {
        return name().toLowerCase(Locale.ROOT);
    }
}
