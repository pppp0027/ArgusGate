package com.pppp.argusgate.core.request;

import java.net.URI;
import java.util.List;
import java.util.Map;

public record GatewayRequest(String method, URI target, Map<String, List<String>> headers,
                             byte[] body, String remoteAddress, String traceId) {

    public List<String> headerValues(String name) {
        return headers.entrySet().stream()
                .filter(entry -> entry.getKey().equalsIgnoreCase(name))
                .flatMap(entry -> entry.getValue().stream()).toList();
    }

    public String firstHeader(String name) {
        return headerValues(name).stream().findFirst().orElse(null);
    }

    public String path() {
        return target == null || target.getRawPath() == null ? "-" : target.getRawPath();
    }

    @Override
    public String toString() {
        return "GatewayRequest[method=" + method + ", path=" + path() + ", traceId=" + traceId + "]";
    }
}
