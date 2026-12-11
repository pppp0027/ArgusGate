package com.pppp.argusgate.sdk.registration;

import com.pppp.argusgate.sdk.annotation.ArgusGateProtocol;

import java.util.List;

/** A declaration whose string properties have already been resolved by the scanner. */
public record EndpointDefinition(String service, ArgusGateProtocol protocol, String group,
                                 String port, String weight, String version, List<String> metadata) {
    public EndpointDefinition {
        metadata = List.copyOf(metadata);
    }

    @Override
    public String toString() {
        return "EndpointDefinition[protocol=" + protocol + "]";
    }
}
