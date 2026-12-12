package com.pppp.argusgate.core.registry;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.regex.Pattern;

/** Raw discovery values are retained so one malformed instance can be rejected independently. */
public record UpstreamInstance(String serviceName, String instanceId, String host, int port, double weight,
                               boolean healthy, boolean enabled, String scheme,
                               ServiceVersionStatus versionStatus, String serviceVersion) {

    // Keeps : for the service:cluster:ip:port fallback (including IPv6) and #/@ for Nacos's
    // default ip#port#cluster#group@@service instanceId while keeping key=value access logs safe.
    private static final Pattern SAFE_INSTANCE_ID = Pattern.compile("[A-Za-z0-9._:#@-]{1,256}");

    public UpstreamInstance(String serviceName, String instanceId, String host, int port, double weight,
                            boolean healthy, boolean enabled, String scheme) {
        this(serviceName, instanceId, host, port, weight, healthy, enabled, scheme,
                ServiceVersionStatus.ABSENT, null);
    }

    public UpstreamInstance {
        if (versionStatus == null) {
            versionStatus = ServiceVersionStatus.ABSENT;
        }
        if (versionStatus == ServiceVersionStatus.VALID
                && ServiceVersionStatus.classify(serviceVersion) != ServiceVersionStatus.VALID) {
            throw new IllegalArgumentException("a valid service version is required");
        }
        if (versionStatus != ServiceVersionStatus.VALID && serviceVersion != null) {
            throw new IllegalArgumentException("only a valid service version may carry a value");
        }
    }

    public boolean selectable() {
        if (!healthy || !enabled || !Double.isFinite(weight) || weight <= 0 || port < 1 || port > 65535
                || serviceName == null || !serviceName.matches("[A-Za-z0-9._-]+")
                || instanceId == null || !SAFE_INSTANCE_ID.matcher(instanceId).matches()
                || host == null || host.isBlank()
                || !("http".equals(scheme) || "https".equals(scheme) || "dubbo".equals(scheme))) {
            return false;
        }
        try {
            URI address = new URI(scheme, null, host, port, null, null, null);
            return address.getHost() != null;
        } catch (URISyntaxException exception) {
            return false;
        }
    }

    /** Gray selection only considers instances with a declared, well-formed service version. */
    public boolean grayEligible() {
        return versionStatus == ServiceVersionStatus.VALID;
    }

    public boolean hasServiceVersion(String version) {
        return versionStatus == ServiceVersionStatus.VALID && serviceVersion.equals(version);
    }
}
