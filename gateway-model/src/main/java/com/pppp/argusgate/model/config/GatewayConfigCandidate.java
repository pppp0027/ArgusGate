package com.pppp.argusgate.model.config;

import java.util.List;

import com.pppp.argusgate.model.auth.ApiKey;
import com.pppp.argusgate.model.route.Route;

/** A complete replacement of routes and credentials, without a runtime version. */
public record GatewayConfigCandidate(List<Route> routes, List<ApiKey> apiKeys) {

    public GatewayConfigCandidate {
        routes = copy(routes, "argusgate.routes");
        apiKeys = copy(apiKeys, "argusgate.api-keys");
    }

    private static <T> List<T> copy(List<T> values, String field) {
        if (values == null) {
            throw new IllegalArgumentException(field + " must not be null");
        }
        for (int index = 0; index < values.size(); index++) {
            if (values.get(index) == null) {
                throw new IllegalArgumentException(field + "[" + index + "] must not be null");
            }
        }
        return List.copyOf(values);
    }

    @Override
    public String toString() {
        return "GatewayConfigCandidate[routeCount=" + routes.size() + ", keyCount=" + apiKeys.size() + "]";
    }
}
