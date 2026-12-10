package com.pppp.argusgate.core.config;

/**
 * Runtime capabilities available to every configuration compile. A configuration may only
 * reference features that were enabled at startup; the same gate is used for bootstrap and
 * every runtime update so Nacos cannot bypass it.
 */
public record GatewayConfigCapabilities(boolean serviceDiscovery, boolean rateLimit, boolean dubbo) {
    public GatewayConfigCapabilities(boolean serviceDiscovery, boolean rateLimit) {
        this(serviceDiscovery, rateLimit, false);
    }
}
