package com.pppp.argusgate.core.error;

import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pppp.argusgate.core.ratelimit.RateLimitHeaders;
import com.pppp.argusgate.core.request.GatewayResponse;
import com.pppp.argusgate.core.request.RequestContext;

public final class GatewayErrors {

    private final ObjectMapper mapper;

    public GatewayErrors(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    public GatewayResponse failure(RequestContext context, Throwable failure, boolean upstream) {
        Throwable cause = unwrap(failure);
        if (cause instanceof GatewayException exception) {
            GatewayResponse response = response(context, exception.code());
            Map<String, List<String>> headers = new LinkedHashMap<>(response.headers());
            exception.headers().forEach((name, value) -> headers.put(name, List.of(value)));
            // The current decision wins over any same-named headers the error itself carries.
            RateLimitHeaders.replaceIn(headers, context.rateLimitResponseHeaders());
            return new GatewayResponse(response.status(), headers, response.body());
        }
        GatewayErrorCode code = GatewayErrorCode.INTERNAL_ERROR;
        if (upstream) {
            if (cause instanceof HttpConnectTimeoutException) {
                code = GatewayErrorCode.BAD_GATEWAY;
            } else if (cause instanceof HttpTimeoutException || cause instanceof TimeoutException) {
                code = GatewayErrorCode.GATEWAY_TIMEOUT;
            } else {
                code = GatewayErrorCode.BAD_GATEWAY;
            }
        }
        return response(context, code);
    }

    public GatewayResponse response(RequestContext context, GatewayErrorCode code) {
        context.errorCode(code);
        try {
            byte[] body = mapper.writeValueAsBytes(Map.of("code", code.name(), "message", code.message(),
                    "traceId", context.traceId()));
            Map<String, List<String>> headers = new LinkedHashMap<>();
            headers.put("Content-Type", List.of("application/json; charset=UTF-8"));
            headers.put("X-Trace-Id", List.of(context.traceId()));
            if (code == GatewayErrorCode.UNAUTHORIZED) {
                headers.put("WWW-Authenticate", List.of("ApiKey realm=\"ArgusGate\""));
            }
            RateLimitHeaders.replaceIn(headers, context.rateLimitResponseHeaders());
            return new GatewayResponse(code.status(), headers, body);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Cannot serialize gateway error", exception);
        }
    }

    public GatewayResponse withTraceId(RequestContext context, GatewayResponse response) {
        Map<String, List<String>> headers = new LinkedHashMap<>(response.headers());
        headers.keySet().removeIf(name -> name.equalsIgnoreCase("x-trace-id"));
        headers.put("X-Trace-Id", List.of(context.traceId()));
        return new GatewayResponse(response.status(), headers, response.body());
    }

    public static Throwable unwrap(Throwable failure) {
        Throwable cause = failure;
        while ((cause instanceof CompletionException || cause instanceof ExecutionException) && cause.getCause() != null) {
            cause = cause.getCause();
        }
        return cause;
    }
}
