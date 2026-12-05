package com.pppp.argusgate.core.request;

import java.util.List;
import java.util.Map;

public record GatewayResponse(int status, Map<String, List<String>> headers, byte[] body) {
}
