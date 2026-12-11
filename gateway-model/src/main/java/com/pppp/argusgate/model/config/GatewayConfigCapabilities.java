package com.pppp.argusgate.model.config;

/**
 * Runtime capabilities available to configuration validation. A configuration may only
 * reference features enabled by the target gateway; the same gate is used at startup,
 * on every runtime update and before an administrator publishes a draft.
 */
public record GatewayConfigCapabilities(boolean serviceDiscovery, boolean rateLimit, boolean dubbo) {
    public GatewayConfigCapabilities(boolean serviceDiscovery, boolean rateLimit) {
        this(serviceDiscovery, rateLimit, false);
    }
}
