package com.pppp.argusgate.core.resilience;

import java.util.Locale;

/** Three circuit states plus the log-only "disabled" view used when a route has no policy. */
public enum CircuitState {
    DISABLED,
    CLOSED,
    OPEN,
    HALF_OPEN;

    public String logValue() {
        return name().toLowerCase(Locale.ROOT);
    }
}
