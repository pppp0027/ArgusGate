package com.pppp.argusgate.core.registry;

import com.pppp.argusgate.model.route.GrayPolicy;

/** Whether discovery metadata declared a usable service version for gray routing. */
public enum ServiceVersionStatus {
    ABSENT,
    VALID,
    INVALID;

    public static final String METADATA_KEY = "argusgate.service.version";

    public static ServiceVersionStatus classify(String value) {
        if (value == null) {
            return ABSENT;
        }
        return GrayPolicy.validServiceVersion(value) ? VALID : INVALID;
    }
}
