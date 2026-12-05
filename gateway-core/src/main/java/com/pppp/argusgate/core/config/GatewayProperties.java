package com.pppp.argusgate.core.config;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import com.pppp.argusgate.model.auth.ApiKey;
import com.pppp.argusgate.model.route.AuthPolicy;
import com.pppp.argusgate.model.route.Route;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.unit.DataSize;

@ConfigurationProperties(prefix = "argusgate")
public class GatewayProperties {

    private final Server server = new Server();
    private final Upstream upstream = new Upstream();
    private List<RouteProperties> routes = new ArrayList<>();
    private List<ApiKeyProperties> apiKeys = new ArrayList<>();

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
                    item.upstreamUri, item.stripPrefix, parseAuthPolicy(item.authPolicy, index));
            if (!ids.add(route.routeId())) {
                throw new IllegalArgumentException("argusgate.routes: duplicate route-id " + route.routeId());
            }
            result.add(route);
        }
        return List.copyOf(result);
    }

    public List<ApiKey> validatedApiKeys(List<Route> routes) {
        if (apiKeys == null) {
            throw new IllegalArgumentException("argusgate.api-keys must not be null");
        }
        if (apiKeys.isEmpty() && routes.stream().anyMatch(route -> route.authPolicy() == AuthPolicy.API_KEY)) {
            throw new IllegalArgumentException("argusgate.api-keys must not be empty when a route uses API_KEY");
        }
        Set<String> routeIds = new HashSet<>();
        routes.forEach(route -> routeIds.add(route.routeId()));
        Set<String> keyIds = new HashSet<>();
        Set<String> hashes = new HashSet<>();
        List<ApiKey> result = new ArrayList<>();
        for (int index = 0; index < apiKeys.size(); index++) {
            String prefix = "argusgate.api-keys[" + index + "]";
            ApiKeyProperties item = apiKeys.get(index);
            if (item == null) {
                throw new IllegalArgumentException(prefix + " must not be null");
            }
            ApiKey.Status status = parseStatus(item.status, prefix);
            Instant expiresAt = parseExpiresAt(item.expiresAt, prefix);
            if (item.allowedRoutes == null || item.allowedRoutes.isEmpty()) {
                throw new IllegalArgumentException(prefix + ".allowed-routes must not be empty");
            }
            Set<String> allowedRoutes = new LinkedHashSet<>();
            for (int routeIndex = 0; routeIndex < item.allowedRoutes.size(); routeIndex++) {
                String routeId = item.allowedRoutes.get(routeIndex);
                String field = prefix + ".allowed-routes[" + routeIndex + "]";
                if (routeId == null || routeId.isBlank()) {
                    throw new IllegalArgumentException(field + " must not be blank");
                }
                if (!allowedRoutes.add(routeId)) {
                    throw new IllegalArgumentException(field + " must not duplicate another allowed route");
                }
                if (!routeIds.contains(routeId)) {
                    throw new IllegalArgumentException(field + " must reference an existing route-id");
                }
            }
            ApiKey key;
            try {
                key = new ApiKey(item.keyId, item.owner, item.keyHash, status, expiresAt, allowedRoutes);
            } catch (IllegalArgumentException exception) {
                throw new IllegalArgumentException(prefix + "." + exception.getMessage());
            }
            if (!keyIds.add(key.keyId())) {
                throw new IllegalArgumentException(prefix + ".key-id must be unique");
            }
            if (!hashes.add(key.keyHash())) {
                throw new IllegalArgumentException(prefix + ".key-hash must be unique");
            }
            result.add(key);
        }
        return List.copyOf(result);
    }

    private AuthPolicy parseAuthPolicy(String value, int index) {
        String field = "argusgate.routes[" + index + "].auth-policy";
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " must be explicitly set to NONE or API_KEY");
        }
        try {
            return AuthPolicy.valueOf(value);
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException(field + " must be NONE or API_KEY");
        }
    }

    private ApiKey.Status parseStatus(String value, String prefix) {
        if (value == null) {
            throw new IllegalArgumentException(prefix + ".status must be ACTIVE or DISABLED");
        }
        try {
            return ApiKey.Status.valueOf(value);
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException(prefix + ".status must be ACTIVE or DISABLED");
        }
    }

    private Instant parseExpiresAt(String value, String prefix) {
        if (value == null) {
            return null;
        }
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException exception) {
            throw new IllegalArgumentException(prefix + ".expires-at must be an ISO-8601 instant");
        }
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
    public List<ApiKeyProperties> getApiKeys() { return apiKeys; }
    public void setApiKeys(List<ApiKeyProperties> apiKeys) { this.apiKeys = apiKeys; }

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
        private String authPolicy;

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
        public String getAuthPolicy() { return authPolicy; }
        public void setAuthPolicy(String authPolicy) { this.authPolicy = authPolicy; }
    }

    public static class ApiKeyProperties {
        private String keyId;
        private String owner;
        private String keyHash;
        private String status;
        private String expiresAt;
        private List<String> allowedRoutes = new ArrayList<>();

        public String getKeyId() { return keyId; }
        public void setKeyId(String keyId) { this.keyId = keyId; }
        public String getOwner() { return owner; }
        public void setOwner(String owner) { this.owner = owner; }
        public String getKeyHash() { return keyHash; }
        public void setKeyHash(String keyHash) { this.keyHash = keyHash; }
        public String getStatus() { return status; }
        public void setStatus(String status) { this.status = status; }
        public String getExpiresAt() { return expiresAt; }
        public void setExpiresAt(String expiresAt) { this.expiresAt = expiresAt; }
        public List<String> getAllowedRoutes() { return allowedRoutes; }
        public void setAllowedRoutes(List<String> allowedRoutes) { this.allowedRoutes = allowedRoutes; }
    }
}
