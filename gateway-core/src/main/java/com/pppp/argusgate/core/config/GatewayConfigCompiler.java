package com.pppp.argusgate.core.config;

import java.time.Clock;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import com.pppp.argusgate.core.auth.ApiKeyAuthenticator;
import com.pppp.argusgate.core.route.RouteTable;
import com.pppp.argusgate.model.auth.ApiKey;
import com.pppp.argusgate.model.config.GatewayConfigCandidate;
import com.pppp.argusgate.model.route.AuthPolicy;
import com.pppp.argusgate.model.route.Route;

/** Whole-configuration rules shared by startup and every runtime update. */
public final class GatewayConfigCompiler {

    private final Clock clock;

    public GatewayConfigCompiler(Clock clock) {
        this.clock = Objects.requireNonNull(clock);
    }

    public GatewayConfigSnapshot compile(GatewayConfigCandidate candidate, long version) {
        if (candidate == null) {
            throw new IllegalArgumentException("argusgate configuration candidate must not be null");
        }
        if (version < 1) {
            throw new IllegalArgumentException("config.version must be positive");
        }
        if (candidate.routes().isEmpty()) {
            throw new IllegalArgumentException("argusgate.routes must not be empty");
        }
        Set<String> routeIds = new HashSet<>();
        Map<String, Set<String>> methodsByPattern = new HashMap<>();
        boolean protectedRoute = false;
        for (int index = 0; index < candidate.routes().size(); index++) {
            Route route = candidate.routes().get(index);
            String field = "argusgate.routes[" + index + "]";
            if (!routeIds.add(route.routeId())) {
                throw new IllegalArgumentException(field + ".route-id must be unique");
            }
            Set<String> methods = methodsByPattern.computeIfAbsent(route.pathPattern(), ignored -> new HashSet<>());
            for (String method : route.methods()) {
                if (!methods.add(method)) {
                    throw new IllegalArgumentException(field + ".methods must not overlap another route with the same path-pattern");
                }
            }
            protectedRoute |= route.authPolicy() == AuthPolicy.API_KEY;
        }
        if (protectedRoute && candidate.apiKeys().isEmpty()) {
            throw new IllegalArgumentException("argusgate.api-keys must not be empty when a route uses API_KEY");
        }
        Set<String> keyIds = new HashSet<>();
        Set<String> hashes = new HashSet<>();
        for (int index = 0; index < candidate.apiKeys().size(); index++) {
            ApiKey key = candidate.apiKeys().get(index);
            String field = "argusgate.api-keys[" + index + "]";
            if (!keyIds.add(key.keyId())) {
                throw new IllegalArgumentException(field + ".key-id must be unique");
            }
            if (!hashes.add(key.keyHash())) {
                throw new IllegalArgumentException(field + ".key-hash must be unique");
            }
            if (!routeIds.containsAll(key.allowedRoutes())) {
                throw new IllegalArgumentException(field + ".allowed-routes must reference existing route IDs");
            }
        }
        RouteTable routes = new RouteTable(candidate.routes());
        ApiKeyAuthenticator authenticator = new ApiKeyAuthenticator(candidate.apiKeys(), clock);
        return new GatewayConfigSnapshot(version, clock.instant(), routes, authenticator,
                candidate.routes().size(), candidate.apiKeys().size());
    }
}
