package com.pppp.argusgate.core.registry;

/** Identity of one concrete endpoint; a reused instance ID with a new address is a new instance. */
public record InstanceKey(String serviceName, String instanceId, String scheme, String host, int port) {

    public InstanceKey {
        if (serviceName == null || instanceId == null || scheme == null || host == null
                || port < 1 || port > 65535) {
            throw new IllegalArgumentException("instance key must identify a concrete endpoint");
        }
    }

    public static InstanceKey of(UpstreamInstance instance) {
        return new InstanceKey(instance.serviceName(), instance.instanceId(), instance.scheme(),
                instance.host(), instance.port());
    }
}
