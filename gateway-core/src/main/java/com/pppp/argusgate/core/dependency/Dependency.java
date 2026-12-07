package com.pppp.argusgate.core.dependency;

/** Externally observed dependencies; the label value is part of the metric and health contract. */
public enum Dependency {
    NACOS_CONFIG("nacos_config"),
    NACOS_DISCOVERY("nacos_discovery"),
    REDIS("redis");

    private final String label;

    Dependency(String label) {
        this.label = label;
    }

    public String label() {
        return label;
    }
}
