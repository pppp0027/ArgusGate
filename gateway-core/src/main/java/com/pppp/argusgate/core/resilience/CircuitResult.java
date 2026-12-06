package com.pppp.argusgate.core.resilience;

/** The single logical result a circuit breaker is allowed to record. */
public enum CircuitResult {
    SUCCESS,
    FAILURE,
    NOT_RECORDED
}
