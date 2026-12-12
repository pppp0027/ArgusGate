package com.pppp.argusgate.core.invoker;

import com.pppp.argusgate.core.gray.GrayReason;

/**
 * One attempt's resolution. Gray unavailability is distinct from the legacy exhausted-instance
 * path so the terminal can return the gray contract's 503 without changing non-gray semantics.
 */
public sealed interface UpstreamResolution {

    record Selected(ResolvedTarget target, GrayReason fallbackReason) implements UpstreamResolution {
        public Selected(ResolvedTarget target) {
            this(target, null);
        }
    }

    record GrayUnavailable(GrayReason reason) implements UpstreamResolution {
    }

    record NoInstance() implements UpstreamResolution {
    }
}
