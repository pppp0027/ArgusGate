package com.pppp.argusgate.core.dependency;

import java.time.Instant;
import java.util.Objects;

/** Safe health detail for one dependency; it never carries addresses, credentials or instances. */
public record DependencyStatus(Dependency dependency, DependencyState state, boolean enabled, Instant lastSuccess) {

    public DependencyStatus {
        Objects.requireNonNull(dependency, "dependency");
        Objects.requireNonNull(state, "state");
        if (!enabled && state != DependencyState.DISABLED) {
            throw new IllegalArgumentException("a disabled dependency must report DISABLED");
        }
    }
}
