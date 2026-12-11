package com.pppp.argusgate.sdk.registration;

import com.pppp.argusgate.sdk.annotation.ArgusGateProtocol;

import java.util.Map;

/** Immutable effective endpoint ready for registration by an infrastructure adapter. */
public record ServiceEndpoint(String service, ArgusGateProtocol protocol, String group,
                              String ip, int port, double weight, Map<String, String> metadata) {
    public ServiceEndpoint {
        metadata = Map.copyOf(metadata);
    }

    @Override
    public String toString() {
        return "ServiceEndpoint[service=" + service + ", protocol=" + protocol
                + ", group=" + group + ", ip=" + ip + ", port=" + port + ", weight=" + weight + "]";
    }
}
