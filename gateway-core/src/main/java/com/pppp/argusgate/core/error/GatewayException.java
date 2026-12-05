package com.pppp.argusgate.core.error;

import java.util.Map;

public class GatewayException extends RuntimeException {

    private final GatewayErrorCode code;
    private final Map<String, String> headers;

    public GatewayException(GatewayErrorCode code) {
        this(code, Map.of());
    }

    public GatewayException(GatewayErrorCode code, Map<String, String> headers) {
        super(code.message());
        this.code = code;
        this.headers = Map.copyOf(headers);
    }

    public GatewayErrorCode code() { return code; }
    public Map<String, String> headers() { return headers; }
}
