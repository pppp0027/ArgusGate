package com.pppp.argusgate.core.registry;

import java.time.Duration;

/** Startup-only passive instance health thresholds. */
public record InstanceHealthSettings(int failureThreshold, Duration ejectionDuration,
                                     Duration maxEjectionDuration) {

    public static final InstanceHealthSettings DEFAULTS = new InstanceHealthSettings(
            3, Duration.ofSeconds(30), Duration.ofMinutes(5));

    public InstanceHealthSettings {
        if (failureThreshold < 1 || failureThreshold > 100) {
            throw new IllegalArgumentException("failure-threshold must be between 1 and 100");
        }
        if (ejectionDuration == null || ejectionDuration.compareTo(Duration.ofMillis(100)) < 0
                || ejectionDuration.compareTo(Duration.ofMinutes(10)) > 0) {
            throw new IllegalArgumentException("ejection-duration must be between 100ms and 10m");
        }
        if (maxEjectionDuration == null || maxEjectionDuration.compareTo(ejectionDuration) < 0
                || maxEjectionDuration.compareTo(Duration.ofHours(1)) > 0) {
            throw new IllegalArgumentException("max-ejection-duration must be between ejection-duration and 1h");
        }
    }
}
