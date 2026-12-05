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
            throw new IllegalArgumentException("path-pattern must be an absolute path");
        }
        String literal = pathPattern.endsWith("/**")
                ? pathPattern.substring(0, pathPattern.length() - 3) : pathPattern;
        if (literal.contains("*") || literal.contains("?") || literal.contains("#")) {
            throw new IllegalArgumentException("only a trailing /** wildcard is supported");
        }
        try {
            URI.create(literal.isEmpty() ? "/" : literal);
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException("path-pattern must be a valid URI path");
        }
        if (methods == null || methods.isEmpty()) {
            throw new IllegalArgumentException("methods must not be empty");
        }
        Set<String> normalized = new LinkedHashSet<>();
        for (String method : methods) {
            if (method == null || !method.matches("[!#$%&'*+.^_`|~0-9A-Za-z-]+")) {
                throw new IllegalArgumentException("invalid HTTP method");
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
            throw new IllegalArgumentException("upstream-uri must be an HTTP(S) origin or base path without credentials, query or fragment");
        }
        if (stripPrefix < 0) {
            throw new IllegalArgumentException("strip-prefix must not be negative");
        }
        int literalSegments = 0;
        for (String segment : literal.split("/")) {
            if (!segment.isEmpty()) {
                literalSegments++;
            }
        }
        if (stripPrefix > literalSegments) {
            throw new IllegalArgumentException("strip-prefix must not exceed literal path segment count");
        }
        if (authPolicy == null) {
            throw new IllegalArgumentException("auth-policy must be explicitly declared");
        }
    }
}
