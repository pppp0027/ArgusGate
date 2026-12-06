package com.pppp.argusgate.core.route;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

import com.pppp.argusgate.core.error.GatewayErrorCode;
import com.pppp.argusgate.core.error.GatewayException;
import com.pppp.argusgate.model.route.Route;

public final class RouteTable {

    private final List<Route> routes;

    public RouteTable(List<Route> routes) {
        List<Route> ordered = new ArrayList<>(routes);
        ordered.sort(Comparator.comparingInt(this::specificity).reversed());
        this.routes = List.copyOf(ordered);
    }

    /** Immutable routes in matching order; used to reconcile per-route state on publication. */
    public List<Route> routes() {
        return routes;
    }

    public RouteMatch match(String method, String rawPath) {
        List<Route> candidates = routes.stream().filter(route -> matchesPath(route, rawPath)).toList();
        if (candidates.isEmpty()) {
            throw new GatewayException(GatewayErrorCode.ROUTE_NOT_FOUND);
        }
        int best = specificity(candidates.get(0));
        TreeSet<String> allowed = new TreeSet<>();
        for (Route route : candidates) {
            if (specificity(route) != best) {
                break;
            }
            if (route.methods().contains(method)) {
                return new RouteMatch(route, stripPrefix(rawPath, route.stripPrefix()));
            }
            allowed.addAll(route.methods());
        }
        throw new GatewayException(GatewayErrorCode.METHOD_NOT_ALLOWED,
                Map.of("Allow", String.join(", ", allowed)));
    }

    private boolean matchesPath(Route route, String path) {
        String pattern = route.pathPattern();
        if (!pattern.endsWith("/**")) {
            return pattern.equals(path);
        }
        String prefix = prefix(pattern);
        return path.equals(prefix) || path.startsWith(prefix + "/");
    }

    /**
     * Longer literal bases are more specific; an exact pattern outranks a prefix of the same base.
     */
    private int specificity(Route route) {
        String pattern = route.pathPattern();
        return pattern.endsWith("/**") ? prefix(pattern).length() * 2 : pattern.length() * 2 + 1;
    }

    private String prefix(String pattern) {
        return pattern.substring(0, pattern.length() - 3);
    }

    private String stripPrefix(String path, int segments) {
        int start = 0;
        for (int count = 0; count < segments; count++) {
            int next = path.indexOf('/', start + 1);
            if (next < 0) {
                return "/";
            }
            start = next;
        }
        return path.substring(start);
    }
}
