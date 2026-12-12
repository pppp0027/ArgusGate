package com.pppp.argusgate.core.gray;

import java.util.Locale;

/** The version cohort a logical request is assigned to. */
public enum GrayCohort {
    NONE,
    BASELINE,
    CANDIDATE;

    public String logValue() {
        return name().toLowerCase(Locale.ROOT);
    }
}
