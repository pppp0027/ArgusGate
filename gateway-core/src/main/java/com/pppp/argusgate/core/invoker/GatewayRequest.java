package com.pppp.argusgate.core.invoker;

import java.net.URI;
import java.util.List;
import java.util.Map;

public record GatewayRequest(String method, URI target, Map<String, List<String>> headers,
                             byte[] body, String remoteAddress, String traceId) {

    public String firstHeader(String name) {
        return headers.entrySet().stream()
                .filter(entry -> entry.getKey().equalsIgnoreCase(name))
                .flatMap(entry -> entry.getValue().stream())
                .findFirst().orElse(null);
    }
}
