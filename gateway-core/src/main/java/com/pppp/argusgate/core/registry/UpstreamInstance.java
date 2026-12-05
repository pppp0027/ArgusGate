package com.pppp.argusgate.core.registry;

import java.net.URI;
import java.net.URISyntaxException;

/** Raw discovery values are retained so one malformed instance can be rejected independently. */
public record UpstreamInstance(String serviceName, String instanceId, String host, int port, double weight,
                               boolean healthy, boolean enabled, String scheme) {

    public boolean selectable() {
        if (!healthy || !enabled || !Double.isFinite(weight) || weight <= 0 || port < 1 || port > 65535
                || serviceName == null || !serviceName.matches("[A-Za-z0-9._-]+")
                || instanceId == null || instanceId.isBlank() || instanceId.chars().anyMatch(Character::isISOControl)
                || host == null || host.isBlank() || !("http".equals(scheme) || "https".equals(scheme))) {
            return false;
        }
        try {
            URI address = new URI(scheme, null, host, port, null, null, null);
            return address.getHost() != null;
        } catch (URISyntaxException exception) {
            return false;
        }
    }
}
