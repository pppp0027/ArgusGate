package com.pppp.argusgate.core.registry;

/** Identity of one concrete endpoint; a reused instance ID with a new address or version is new. */
public record InstanceKey(String serviceName, String instanceId, String scheme, String host, int port,
                          ServiceVersionStatus versionStatus, String serviceVersion) {

    public InstanceKey(String serviceName, String instanceId, String scheme, String host, int port) {
        this(serviceName, instanceId, scheme, host, port, ServiceVersionStatus.ABSENT, null);
    }

    public InstanceKey {
        if (serviceName == null || instanceId == null || scheme == null || host == null
                || port < 1 || port > 65535) {
            throw new IllegalArgumentException("instance key must identify a concrete endpoint");
        }
        if (versionStatus == null) {
            versionStatus = ServiceVersionStatus.ABSENT;
        }
        if (versionStatus == ServiceVersionStatus.VALID && serviceVersion == null) {
            throw new IllegalArgumentException("a valid service version must not be null");
        }
        if (versionStatus != ServiceVersionStatus.VALID && serviceVersion != null) {
            throw new IllegalArgumentException("only a valid service version may carry a value");
        }
    }

    public static InstanceKey of(UpstreamInstance instance) {
        return new InstanceKey(instance.serviceName(), instance.instanceId(), instance.scheme(),
                instance.host(), instance.port(), instance.versionStatus(), instance.serviceVersion());
    }
}
