package com.pppp.argusgate.core.invoker;

import java.net.URI;

import com.pppp.argusgate.core.registry.InstanceSelection;
import com.pppp.argusgate.core.registry.UpstreamInstance;

/**
 * One attempt's base URI. Static targets carry no discovery instance or health handle.
 */
public record ResolvedTarget(URI base, UpstreamInstance instance, InstanceSelection selection) {

    public ResolvedTarget {
        if ((base == null && (instance == null || !"dubbo".equals(instance.scheme())))
                || (instance == null) != (selection == null)) {
            throw new IllegalArgumentException("resolved target is inconsistent");
        }
    }

    public boolean staticTarget() {
        return instance == null;
    }
}
