package com.pppp.argusgate.core.registry;

import java.time.Instant;

/** A passive-health state change, logged once by the directory. */
public record InstanceHealthEvent(InstanceKey key, Kind kind, String reason, Instant nextProbeAt) {

    public enum Kind {
        EJECTED,
        RECOVERED
    }

    public InstanceHealthEvent {
        if (key == null || kind == null || reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("instance health event is incomplete");
        }
    }
}
