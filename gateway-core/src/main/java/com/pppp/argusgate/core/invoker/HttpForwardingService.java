package com.pppp.argusgate.core.invoker;

import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pppp.argusgate.core.error.GatewayErrorCode;
import com.pppp.argusgate.core.error.GatewayException;
import com.pppp.argusgate.core.route.RouteMatch;
import com.pppp.argusgate.core.route.RouteTable;

public final class HttpForwardingService {

    private final RouteTable routes;
    private final HttpUpstreamInvoker invoker;
    private final ObjectMapper mapper;

    public HttpForwardingService(RouteTable routes, HttpUpstreamInvoker invoker, ObjectMapper mapper) {
        this.routes = routes;
        this.invoker = invoker;
        this.mapper = mapper;
    }

    public static String traceId(String candidate) {
        return candidate != null && candidate.matches("[A-Za-z0-9_-]{1,64}")
                ? candidate : UUID.randomUUID().toString();
    }

    public CompletableFuture<GatewayResponse> forward(GatewayRequest request) {
        try {
            if (request.method().equals("CONNECT") || request.target().isAbsolute()
                    || request.target().getRawAuthority() != null || request.target().getRawFragment() != null
                    || request.target().getRawPath() == null || !request.target().getRawPath().startsWith("/")) {
                return CompletableFuture.completedFuture(error(GatewayErrorCode.BAD_REQUEST, request.traceId()));
            }
            RouteMatch match = routes.match(request.method(), request.target().getRawPath());
            CompletableFuture<GatewayResponse> upstream = invoker.invoke(match, request);
            CompletableFuture<GatewayResponse> result = upstream.handle((response, failure) -> {
                if (failure != null) {
                    return error(mapFailure(failure), request.traceId());
                }
                Map<String, List<String>> headers = new LinkedHashMap<>(response.headers());
                headers.keySet().removeIf(name -> name.equalsIgnoreCase("x-trace-id"));
                headers.put("X-Trace-Id", List.of(request.traceId()));
                return new GatewayResponse(response.status(), headers, response.body());
            });
            result.whenComplete((response, failure) -> {
                if (result.isCancelled()) {
                    upstream.cancel(true);
                }
            });
            return result;
        } catch (GatewayException exception) {
            GatewayResponse response = error(exception.code(), request.traceId());
            Map<String, List<String>> headers = new LinkedHashMap<>(response.headers());
            exception.headers().forEach((name, value) -> headers.put(name, List.of(value)));
            return CompletableFuture.completedFuture(new GatewayResponse(response.status(), headers, response.body()));
        } catch (IllegalArgumentException exception) {
            return CompletableFuture.completedFuture(error(GatewayErrorCode.BAD_REQUEST, request.traceId()));
        } catch (RuntimeException exception) {
            return CompletableFuture.completedFuture(error(GatewayErrorCode.INTERNAL_ERROR, request.traceId()));
        }
    }

    public GatewayResponse error(GatewayErrorCode code, String traceId) {
        try {
            byte[] body = mapper.writeValueAsBytes(Map.of("code", code.name(), "message", code.message(), "traceId", traceId));
            return new GatewayResponse(code.status(), Map.of("Content-Type", List.of("application/json; charset=UTF-8"),
                    "X-Trace-Id", List.of(traceId)), body);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Cannot serialize gateway error", exception);
        }
    }

    private GatewayErrorCode mapFailure(Throwable failure) {
        Throwable cause = failure;
        while ((cause instanceof CompletionException || cause instanceof ExecutionException) && cause.getCause() != null) {
            cause = cause.getCause();
        }
        if (cause instanceof HttpConnectTimeoutException) {
            return GatewayErrorCode.BAD_GATEWAY;
        }
        return cause instanceof HttpTimeoutException || cause instanceof TimeoutException
                ? GatewayErrorCode.GATEWAY_TIMEOUT : GatewayErrorCode.BAD_GATEWAY;
    }
}
