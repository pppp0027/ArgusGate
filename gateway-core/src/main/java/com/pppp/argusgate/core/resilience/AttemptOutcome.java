package com.pppp.argusgate.core.resilience;

/** Per-attempt result used by passive instance health. */
public enum AttemptOutcome {
    SUCCESS,
    FAILURE,
    CANCELLED,
    NOT_RECORDED
}
