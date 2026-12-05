package com.pppp.argusgate.core.config;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import com.pppp.argusgate.model.route.Route;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.unit.DataSize;

@ConfigurationProperties(prefix = "argusgate")
public class GatewayProperties {

    private final Server server = new Server();
    private final Upstream upstream = new Upstream();
    private List<RouteProperties> routes = new ArrayList<>();

    public List<Route> validatedRoutes() {
        if (server.port < 0 || server.port > 65535) {
            throw new IllegalArgumentException("argusgate.server.port must be between 0 and 65535");
        }
        if (server.maxRequestSize == null || server.maxRequestSize.toBytes() <= 0
                || server.maxRequestSize.toBytes() > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("argusgate.server.max-request-size must be between 1B and 2147483647B");
        }
        validateTimeout(upstream.connectTimeout, "connect-timeout");
        validateTimeout(upstream.responseTimeout, "response-timeout");
        if (routes == null) {
            throw new IllegalArgumentException("argusgate.routes must not be null");
        }
        Set<String> ids = new HashSet<>();
        List<Route> result = new ArrayList<>();
        for (int index = 0; index < routes.size(); index++) {
            RouteProperties item = routes.get(index);
            if (item == null) {
                throw new IllegalArgumentException("argusgate.routes[" + index + "] must not be null");
            }
            Route route = new Route(item.routeId, item.pathPattern,
                    item.methods == null ? null : new LinkedHashSet<>(item.methods),
                    item.upstreamUri, item.stripPrefix);
            if (!ids.add(route.routeId())) {
                throw new IllegalArgumentException("argusgate.routes: duplicate route-id " + route.routeId());
            }
            result.add(route);
        }
        return List.copyOf(result);
    }

    private void validateTimeout(Duration duration, String name) {
        try {
            if (duration == null || duration.isNegative() || duration.isZero() || duration.toMillis() < 1) {
                throw new IllegalArgumentException("argusgate.upstream." + name + " must be at least 1ms");
            }
        } catch (ArithmeticException exception) {
            throw new IllegalArgumentException("argusgate.upstream." + name + " is too large", exception);
        }
    }

    public Server getServer() { return server; }
    public Upstream getUpstream() { return upstream; }
    public List<RouteProperties> getRoutes() { return routes; }
    public void setRoutes(List<RouteProperties> routes) { this.routes = routes; }

    public static class Server {
        private int port = 8080;
        private DataSize maxRequestSize = DataSize.ofMegabytes(1);

        public int getPort() { return port; }
        public void setPort(int port) { this.port = port; }
        public DataSize getMaxRequestSize() { return maxRequestSize; }
        public void setMaxRequestSize(DataSize maxRequestSize) { this.maxRequestSize = maxRequestSize; }
    }

    public static class Upstream {
        private Duration connectTimeout = Duration.ofSeconds(2);
        private Duration responseTimeout = Duration.ofSeconds(3);

        public Duration getConnectTimeout() { return connectTimeout; }
        public void setConnectTimeout(Duration connectTimeout) { this.connectTimeout = connectTimeout; }
        public Duration getResponseTimeout() { return responseTimeout; }
        public void setResponseTimeout(Duration responseTimeout) { this.responseTimeout = responseTimeout; }
    }

    public static class RouteProperties {
        private String routeId;
        private String pathPattern;
        private List<String> methods = new ArrayList<>();
        private URI upstreamUri;
        private int stripPrefix;

        public String getRouteId() { return routeId; }
        public void setRouteId(String routeId) { this.routeId = routeId; }
        public String getPathPattern() { return pathPattern; }
        public void setPathPattern(String pathPattern) { this.pathPattern = pathPattern; }
        public List<String> getMethods() { return methods; }
        public void setMethods(List<String> methods) { this.methods = methods; }
        public URI getUpstreamUri() { return upstreamUri; }
        public void setUpstreamUri(URI upstreamUri) { this.upstreamUri = upstreamUri; }
        public int getStripPrefix() { return stripPrefix; }
        public void setStripPrefix(int stripPrefix) { this.stripPrefix = stripPrefix; }
    }
}
