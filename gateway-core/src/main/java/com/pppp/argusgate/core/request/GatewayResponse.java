package com.pppp.argusgate.core.request;

import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.pppp.argusgate.core.stream.ResponseStream;

public record GatewayResponse(int status, Map<String, List<String>> headers, byte[] body, ResponseStream stream) {

    public GatewayResponse {
        if (stream != null && (status < 200 || status >= 300 || status == 204 || status == 205 || body.length != 0)) {
            throw new IllegalArgumentException("a stream cannot carry a full response");
        }
    }

    public GatewayResponse(int status, Map<String, List<String>> headers, byte[] body) {
        this(status, headers, body, null);
    }

    public static GatewayResponse streaming(Map<String, List<String>> headers, ResponseStream stream) {
        return new GatewayResponse(200, headers, new byte[0], Objects.requireNonNull(stream));
    }

    public GatewayResponse withHeaders(Map<String, List<String>> replacement) {
        return new GatewayResponse(status, replacement, body, stream);
    }
}
