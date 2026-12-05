package com.pppp.argusgate.model.route;

import java.net.URI;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

public record Route(String routeId, String pathPattern, Set<String> methods,
                    URI upstreamUri, int stripPrefix, AuthPolicy authPolicy) {

    public Route {
        if (routeId == null || routeId.isBlank()) {
            throw new IllegalArgumentException("route-id must not be blank");
        }
        if (pathPattern == null || !pathPattern.startsWith("/") || pathPattern.startsWith("//")) {
            throw new IllegalArgumentException("route " + routeId + ": path-pattern must be an absolute path");
        }
        String literal = pathPattern.endsWith("/**")
                ? pathPattern.substring(0, pathPattern.length() - 3) : pathPattern;
        if (literal.contains("*") || literal.contains("?") || literal.contains("#")) {
            throw new IllegalArgumentException("route " + routeId + ": only a trailing /** wildcard is supported");
        }
        try {
            URI.create(literal.isEmpty() ? "/" : literal);
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException("route " + routeId + ": invalid path-pattern", exception);
        }
        if (methods == null || methods.isEmpty()) {
            throw new IllegalArgumentException("route " + routeId + ": methods must not be empty");
        }
        Set<String> normalized = new LinkedHashSet<>();
        for (String method : methods) {
            if (method == null || !method.matches("[!#$%&'*+.^_`|~0-9A-Za-z-]+")) {
                throw new IllegalArgumentException("route " + routeId + ": invalid HTTP method");
            }
            normalized.add(method.toUpperCase(Locale.ROOT));
        }
        methods = Set.copyOf(normalized);
        if (upstreamUri == null || upstreamUri.getScheme() == null
                || !(upstreamUri.getScheme().equalsIgnoreCase("http")
                || upstreamUri.getScheme().equalsIgnoreCase("https"))
                || upstreamUri.getHost() == null || upstreamUri.getPort() < -1
                || upstreamUri.getPort() == 0 || upstreamUri.getPort() > 65535
                || upstreamUri.getUserInfo() != null || upstreamUri.getRawQuery() != null
                || upstreamUri.getRawFragment() != null) {
            throw new IllegalArgumentException("route " + routeId + ": upstream-uri must be an HTTP(S) origin or base path without credentials, query or fragment");
        }
        if (stripPrefix < 0) {
            throw new IllegalArgumentException("route " + routeId + ": strip-prefix must not be negative");
        }
        if (authPolicy == null) {
            throw new IllegalArgumentException("route " + routeId + ": auth-policy must be explicitly declared");
        }
    }
}
