package com.pppp.argusgate.core.dependency;

import java.util.Locale;

/**
 * A dependency state is never inferred from a failed probe: it is the last state reported by
 * the owning connection or subscription. {@code DEGRADED} means the gateway can still serve
 * with cached configuration or {@code FAIL_OPEN} rate limiting.
 */
public enum DependencyState {
    UP,
    DEGRADED,
    DOWN,
    DISABLED;

    public String label() {
        return name().toLowerCase(Locale.ROOT);
    }
}
