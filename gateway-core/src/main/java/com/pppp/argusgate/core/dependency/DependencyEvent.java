package com.pppp.argusgate.core.dependency;

import java.util.Objects;

/** Low-cardinality dependency event used by the metrics boundary. */
public record DependencyEvent(Dependency dependency, String event, String result) {

    public DependencyEvent {
        Objects.requireNonNull(dependency, "dependency");
        if (event == null || event.isBlank() || result == null || result.isBlank()) {
            throw new IllegalArgumentException("dependency event must contain a name and result");
        }
    }
}
