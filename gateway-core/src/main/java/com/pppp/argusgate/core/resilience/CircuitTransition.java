package com.pppp.argusgate.core.resilience;

import java.time.Instant;

/** A completed state change; the registry logs it once and observers apply it once. */
public record CircuitTransition(CircuitState from, CircuitState to, String reason, Instant nextProbeAt,
                                long generation) {

    public CircuitTransition {
        if (from == null || to == null || from == to || reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("circuit transition must contain distinct states and a reason");
        }
        if (generation <= 0) {
            throw new IllegalArgumentException("circuit transition generation must be positive");
        }
    }
}
