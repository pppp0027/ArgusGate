package com.pppp.argusgate.core.config;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import com.pppp.argusgate.core.ratelimit.RateLimitFailureMode;
import com.pppp.argusgate.core.registry.InstanceHealthSettings;
import com.pppp.argusgate.model.auth.ApiKey;
import com.pppp.argusgate.model.config.GatewayConfigCandidate;
import com.pppp.argusgate.model.route.AuthPolicy;
import com.pppp.argusgate.model.route.CircuitBreakerPolicy;
import com.pppp.argusgate.model.route.GrayFallback;
import com.pppp.argusgate.model.route.GrayKey;
import com.pppp.argusgate.model.route.GrayPolicy;
import com.pppp.argusgate.model.route.RateLimitDimension;
import com.pppp.argusgate.model.route.RateLimitPolicy;
import com.pppp.argusgate.model.route.ResiliencePolicy;
import com.pppp.argusgate.model.route.RetryPolicy;
import com.pppp.argusgate.model.route.Route;
import com.pppp.argusgate.model.route.UpstreamTarget;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.unit.DataSize;

@ConfigurationProperties(prefix = "argusgate")
public class GatewayProperties {

    private final Server server = new Server();
    private final Lifecycle lifecycle = new Lifecycle();
    private final Upstream upstream = new Upstream();
    private final Redis redis = new Redis();
    private final InstanceHealth instanceHealth = new InstanceHealth();
    private List<RouteProperties> routes = new ArrayList<>();
    private List<ApiKeyProperties> apiKeys = new ArrayList<>();

    public void validateStartup() {
        if (server.port < 0 || server.port > 65535) {
            throw new IllegalArgumentException("argusgate.server.port must be between 0 and 65535");
        }
        if (server.maxRequestSize == null || server.maxRequestSize.toBytes() <= 0
                || server.maxRequestSize.toBytes() > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("argusgate.server.max-request-size must be between 1B and 2147483647B");
        }
        if (server.largeRequestBudget == null || server.largeRequestBudget.toBytes() < 1) {
            throw new IllegalArgumentException("argusgate.server.large-request-budget must be positive");
        }
        lifecycle.validate();
        validateTimeout(upstream.connectTimeout, "connect-timeout");
        validateTimeout(upstream.responseTimeout, "response-timeout");
        validateTimeout(upstream.sseIdleTimeout, "sse-idle-timeout");
        instanceHealth.validate();
        if (redis.enabled) {
            redis.validate();
        }
    }

    public InstanceHealthSettings toInstanceHealthSettings() {
        return instanceHealth.toSettings();
    }

    public GatewayConfigCandidate toCandidate() {
        return new GatewayConfigCandidate(convertRoutes(), convertApiKeys());
    }

    private List<Route> convertRoutes() {
        if (routes == null) {
            throw new IllegalArgumentException("argusgate.routes must not be null");
        }
        List<Route> result = new ArrayList<>();
        for (int index = 0; index < routes.size(); index++) {
            String prefix = "argusgate.routes[" + index + "]";
            RouteProperties item = routes.get(index);
            if (item == null) {
                throw new IllegalArgumentException(prefix + " must not be null");
            }
            AuthPolicy policy = parseAuthPolicy(item.authPolicy, index);
            RateLimitPolicy rateLimit = item.rateLimit == null ? null : item.rateLimit.toPolicy(prefix);
            ResiliencePolicy resilience = item.resilience == null ? null : item.resilience.toPolicy(prefix);
            GrayPolicy gray = item.gray == null ? null : item.gray.toPolicy(prefix);
            try {
                result.add(new Route(item.routeId, item.pathPattern,
                        item.methods == null ? null : new LinkedHashSet<>(item.methods),
                        item.toTarget(), item.stripPrefix, policy, rateLimit, resilience, gray, item.maxRequestSizeBytes));
            } catch (IllegalArgumentException exception) {
                throw new IllegalArgumentException(prefix + "." + exception.getMessage());
            }
        }
        return result;
    }

    private List<ApiKey> convertApiKeys() {
        if (apiKeys == null) {
            throw new IllegalArgumentException("argusgate.api-keys must not be null");
        }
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
            }
            try {
                result.add(new ApiKey(item.keyId, item.owner, item.keyHash, status, expiresAt, allowedRoutes));
            } catch (IllegalArgumentException exception) {
                throw new IllegalArgumentException(prefix + "." + exception.getMessage());
            }
        }
        return result;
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
    public Lifecycle getLifecycle() { return lifecycle; }
    public Upstream getUpstream() { return upstream; }
    public Redis getRedis() { return redis; }
    public InstanceHealth getInstanceHealth() { return instanceHealth; }
    public List<RouteProperties> getRoutes() { return routes; }
    public void setRoutes(List<RouteProperties> routes) { this.routes = routes; }
    public List<ApiKeyProperties> getApiKeys() { return apiKeys; }
    public void setApiKeys(List<ApiKeyProperties> apiKeys) { this.apiKeys = apiKeys; }

    public static class Server {
        private int port = 8080;
        private DataSize maxRequestSize = DataSize.ofMegabytes(1);
        private DataSize largeRequestBudget = DataSize.ofMegabytes(128);
        private List<String> trustedProxies = List.of();

        public DataSize getLargeRequestBudget() { return largeRequestBudget; }
        public void setLargeRequestBudget(DataSize value) { largeRequestBudget = value; }
        public List<String> getTrustedProxies() { return trustedProxies; }
        public void setTrustedProxies(List<String> proxies) { trustedProxies = List.copyOf(proxies); }

        public int getPort() { return port; }
        public void setPort(int port) { this.port = port; }
        public DataSize getMaxRequestSize() { return maxRequestSize; }
        public void setMaxRequestSize(DataSize maxRequestSize) { this.maxRequestSize = maxRequestSize; }
    }

    public static class Upstream {
        private Duration connectTimeout = Duration.ofSeconds(2);
        private Duration responseTimeout = Duration.ofSeconds(3);

        private Duration sseIdleTimeout = Duration.ofMinutes(6);

        public Duration getSseIdleTimeout() { return sseIdleTimeout; }
        public void setSseIdleTimeout(Duration value) { this.sseIdleTimeout = value; }
        public Duration getConnectTimeout() { return connectTimeout; }
        public void setConnectTimeout(Duration connectTimeout) { this.connectTimeout = connectTimeout; }
        public Duration getResponseTimeout() { return responseTimeout; }
        public void setResponseTimeout(Duration responseTimeout) { this.responseTimeout = responseTimeout; }
    }

    public static class Lifecycle {
        private Duration shutdownTimeout = Duration.ofSeconds(10);

        public void validate() {
            try {
                if (shutdownTimeout == null || shutdownTimeout.compareTo(Duration.ofSeconds(1)) < 0
                        || shutdownTimeout.compareTo(Duration.ofSeconds(60)) > 0) {
                    throw new IllegalArgumentException(
                            "argusgate.lifecycle.shutdown-timeout must be between 1s and 60s");
                }
            } catch (ArithmeticException exception) {
                throw new IllegalArgumentException("argusgate.lifecycle.shutdown-timeout is too large");
            }
        }

        public Duration getShutdownTimeout() { return shutdownTimeout; }
        public void setShutdownTimeout(Duration shutdownTimeout) { this.shutdownTimeout = shutdownTimeout; }
    }

    public static class Redis {
        private boolean enabled;
        private String host = "127.0.0.1";
        private int port = 6379;
        private String username = "";
        private String password = "";
        private int database;
        private boolean ssl;
        private Duration connectTimeout = Duration.ofSeconds(2);
        private Duration commandTimeout = Duration.ofMillis(200);
        private int maxInFlight = 256;
        /*
         * Keep the raw value as a String so an invalid failure mode does not make Spring Boot fail
         * binding when Redis is disabled. It is validated only after Redis is enabled.
         */
        private String failureMode = "FAIL_OPEN";

        public void validate() {
            if (host == null || host.isBlank()
                    || host.chars().anyMatch(ch -> Character.isWhitespace(ch) || Character.isISOControl(ch))) {
                throw new IllegalArgumentException(
                        "argusgate.redis.host must be nonblank without whitespace or control characters");
            }
            if (port < 1 || port > 65535) {
                throw new IllegalArgumentException("argusgate.redis.port must be between 1 and 65535");
            }
            if (database < 0 || database > 15) {
                throw new IllegalArgumentException("argusgate.redis.database must be between 0 and 15");
            }
            validateRedisTimeout(connectTimeout, "connect-timeout");
            validateRedisTimeout(commandTimeout, "command-timeout");
            if (maxInFlight < 1 || maxInFlight > 65536) {
                throw new IllegalArgumentException("argusgate.redis.max-in-flight must be between 1 and 65536");
            }
            if (!isSupportedFailureMode(failureMode)) {
                throw new IllegalArgumentException(
                        "argusgate.redis.failure-mode must be FAIL_OPEN or FAIL_CLOSED");
            }
        }

        /**
         * Resolves the startup failure mode. Disabled Redis deliberately accepts an invalid value
         * because it does not create a client; the filter is also disabled. Enabled Redis must
         * have passed {@link #validate()} first.
         */
        public RateLimitFailureMode resolveFailureMode() {
            if ("FAIL_CLOSED".equals(failureMode)) {
                return RateLimitFailureMode.FAIL_CLOSED;
            }
            if ("FAIL_OPEN".equals(failureMode)) {
                return RateLimitFailureMode.FAIL_OPEN;
            }
            if (enabled) {
                throw new IllegalArgumentException("argusgate.redis.failure-mode must be FAIL_OPEN or FAIL_CLOSED");
            }
            return RateLimitFailureMode.FAIL_OPEN;
        }

        private static boolean isSupportedFailureMode(String value) {
            return "FAIL_OPEN".equals(value) || "FAIL_CLOSED".equals(value);
        }

        private static void validateRedisTimeout(Duration duration, String name) {
            try {
                if (duration == null || duration.isNegative() || duration.toMillis() < 1
                        || duration.compareTo(Duration.ofMinutes(5)) > 0) {
                    throw new IllegalArgumentException("argusgate.redis." + name + " must be between 1ms and 5m");
                }
            } catch (ArithmeticException exception) {
                throw new IllegalArgumentException("argusgate.redis." + name + " is too large");
            }
        }

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public String getHost() { return host; }
        public void setHost(String host) { this.host = host; }
        public int getPort() { return port; }
        public void setPort(int port) { this.port = port; }
        public String getUsername() { return username; }
        public void setUsername(String username) { this.username = username; }
        public String getPassword() { return password; }
        public void setPassword(String password) { this.password = password; }
        public int getDatabase() { return database; }
        public void setDatabase(int database) { this.database = database; }
        public boolean isSsl() { return ssl; }
        public void setSsl(boolean ssl) { this.ssl = ssl; }
        public Duration getConnectTimeout() { return connectTimeout; }
        public void setConnectTimeout(Duration connectTimeout) { this.connectTimeout = connectTimeout; }
        public Duration getCommandTimeout() { return commandTimeout; }
        public void setCommandTimeout(Duration commandTimeout) { this.commandTimeout = commandTimeout; }
        public int getMaxInFlight() { return maxInFlight; }
        public void setMaxInFlight(int maxInFlight) { this.maxInFlight = maxInFlight; }
        public String getFailureMode() { return failureMode; }
        public void setFailureMode(String failureMode) { this.failureMode = failureMode; }
    }

    public static class InstanceHealth {
        private Integer failureThreshold = 3;
        private Duration ejectionDuration = Duration.ofSeconds(30);
        private Duration maxEjectionDuration = Duration.ofMinutes(5);

        public void validate() {
            if (failureThreshold == null || failureThreshold < 1 || failureThreshold > 100) {
                throw new IllegalArgumentException(
                        "argusgate.instance-health.failure-threshold must be between 1 and 100");
            }
            if (ejectionDuration == null || ejectionDuration.compareTo(Duration.ofMillis(100)) < 0
                    || ejectionDuration.compareTo(Duration.ofMinutes(10)) > 0) {
                throw new IllegalArgumentException(
                        "argusgate.instance-health.ejection-duration must be between 100ms and 10m");
            }
            if (maxEjectionDuration == null || maxEjectionDuration.compareTo(ejectionDuration) < 0
                    || maxEjectionDuration.compareTo(Duration.ofHours(1)) > 0) {
                throw new IllegalArgumentException(
                        "argusgate.instance-health.max-ejection-duration must be between ejection-duration and 1h");
            }
        }

        public InstanceHealthSettings toSettings() {
            validate();
            return new InstanceHealthSettings(failureThreshold, ejectionDuration, maxEjectionDuration);
        }

        public Integer getFailureThreshold() { return failureThreshold; }
        public void setFailureThreshold(Integer failureThreshold) { this.failureThreshold = failureThreshold; }
        public Duration getEjectionDuration() { return ejectionDuration; }
        public void setEjectionDuration(Duration ejectionDuration) { this.ejectionDuration = ejectionDuration; }
        public Duration getMaxEjectionDuration() { return maxEjectionDuration; }
        public void setMaxEjectionDuration(Duration maxEjectionDuration) {
            this.maxEjectionDuration = maxEjectionDuration;
        }
    }

    public static class RouteProperties {
        private String routeId;
        private String pathPattern;
        private List<String> methods = new ArrayList<>();
        private URI upstreamUri;
        private boolean upstreamUriPresent;
        private DubboRouteProperties dubbo;
        private boolean dubboPresent;
        private LlmRouteProperties llm;
        private Boolean llmCatalog;
        private int stripPrefix;
        private Integer maxRequestSizeBytes;
        private String authPolicy;
        private RateLimitProperties rateLimit;
        private ResilienceProperties resilience;
        private GrayProperties gray;

        private UpstreamTarget toTarget() {
            int declared = (upstreamUriPresent ? 1 : 0) + (dubboPresent ? 1 : 0)
                    + (llm != null ? 1 : 0) + (llmCatalog != null ? 1 : 0);
            if (declared != 1) {
                throw new IllegalArgumentException("upstream-uri, dubbo, llm or llm-catalog must declare exactly one target");
            }
            if (llm != null) {
                return llm.toTarget();
            }
            if (llmCatalog != null) {
                if (!Boolean.TRUE.equals(llmCatalog)) {
                    throw new IllegalArgumentException("llm-catalog must be true");
                }
                return UpstreamTarget.LlmCatalog.INSTANCE;
            }
            if (dubboPresent) {
                if (dubbo == null) {
                    throw new IllegalArgumentException("dubbo must not be null");
                }
                return dubbo.toTarget();
            }
            return UpstreamTarget.parse(upstreamUri);
        }

        public String getRouteId() { return routeId; }
        public void setRouteId(String routeId) { this.routeId = routeId; }
        public String getPathPattern() { return pathPattern; }
        public void setPathPattern(String pathPattern) { this.pathPattern = pathPattern; }
        public List<String> getMethods() { return methods; }
        public void setMethods(List<String> methods) { this.methods = methods; }
        public URI getUpstreamUri() { return upstreamUri; }
        public void setUpstreamUri(URI upstreamUri) {
            upstreamUriPresent = true;
            this.upstreamUri = upstreamUri;
        }
        public DubboRouteProperties getDubbo() { return dubbo; }
        public LlmRouteProperties getLlm() { return llm; }
        public void setLlm(LlmRouteProperties llm) { this.llm = llm; }
        public Boolean getLlmCatalog() { return llmCatalog; }
        public void setLlmCatalog(Boolean llmCatalog) { this.llmCatalog = llmCatalog; }
        public void setDubbo(DubboRouteProperties dubbo) {
            dubboPresent = true;
            this.dubbo = dubbo;
        }
        public Integer getMaxRequestSizeBytes() { return maxRequestSizeBytes; }
        public void setMaxRequestSizeBytes(Integer value) { maxRequestSizeBytes = value; }
        public int getStripPrefix() { return stripPrefix; }
        public void setStripPrefix(int stripPrefix) { this.stripPrefix = stripPrefix; }
        public String getAuthPolicy() { return authPolicy; }
        public void setAuthPolicy(String authPolicy) { this.authPolicy = authPolicy; }
        public RateLimitProperties getRateLimit() { return rateLimit; }
        public void setRateLimit(RateLimitProperties rateLimit) { this.rateLimit = rateLimit; }
        public ResilienceProperties getResilience() { return resilience; }
        public void setResilience(ResilienceProperties resilience) { this.resilience = resilience; }
        public GrayProperties getGray() { return gray; }
        public void setGray(GrayProperties gray) { this.gray = gray; }
    }

    public static class GrayProperties {
        private String baselineVersion;
        private String candidateVersion;
        private Integer candidateBasisPoints;
        private String key;
        private String headerName;
        private String fallback;

        public GrayPolicy toPolicy(String routePrefix) {
            String prefix = routePrefix + ".gray";
            if (candidateBasisPoints == null) {
                throw new IllegalArgumentException(prefix + ".candidate-basis-points must be set");
            }
            if (key == null) {
                throw new IllegalArgumentException(prefix + ".key must be API_KEY_ID, OWNER or HEADER");
            }
            GrayKey parsedKey;
            try {
                parsedKey = GrayKey.valueOf(key);
            } catch (IllegalArgumentException exception) {
                throw new IllegalArgumentException(prefix + ".key must be API_KEY_ID, OWNER or HEADER");
            }
            GrayFallback parsedFallback = GrayFallback.BASELINE;
            if (fallback != null) {
                try {
                    parsedFallback = GrayFallback.valueOf(fallback);
                } catch (IllegalArgumentException exception) {
                    throw new IllegalArgumentException(prefix + ".fallback must be BASELINE or FAIL");
                }
            }
            try {
                return new GrayPolicy(baselineVersion, candidateVersion, candidateBasisPoints,
                        parsedKey, headerName, parsedFallback);
            } catch (IllegalArgumentException exception) {
                String message = exception.getMessage();
                if (message != null && message.startsWith("gray.")) {
                    message = message.substring("gray.".length());
                }
                throw new IllegalArgumentException(prefix + "." + message);
            }
        }

        public String getBaselineVersion() { return baselineVersion; }
        public void setBaselineVersion(String baselineVersion) { this.baselineVersion = baselineVersion; }
        public String getCandidateVersion() { return candidateVersion; }
        public void setCandidateVersion(String candidateVersion) { this.candidateVersion = candidateVersion; }
        public Integer getCandidateBasisPoints() { return candidateBasisPoints; }
        public void setCandidateBasisPoints(Integer candidateBasisPoints) {
            this.candidateBasisPoints = candidateBasisPoints;
        }
        public String getKey() { return key; }
        public void setKey(String key) { this.key = key; }
        public String getHeaderName() { return headerName; }
        public void setHeaderName(String headerName) { this.headerName = headerName; }
        public String getFallback() { return fallback; }
        public void setFallback(String fallback) { this.fallback = fallback; }
    }

    public static class ResilienceProperties {
        private Duration timeout;
        private RetryProperties retry;
        private CircuitBreakerProperties circuitBreaker;

        public ResiliencePolicy toPolicy(String routePrefix) {
            String prefix = routePrefix + ".resilience";
            if (timeout == null && retry == null && circuitBreaker == null) {
                throw new IllegalArgumentException(prefix
                        + " must declare at least one of timeout, retry or circuit-breaker");
            }
            RetryPolicy retryPolicy = retry == null ? null : retry.toPolicy(prefix);
            CircuitBreakerPolicy circuitPolicy = circuitBreaker == null ? null : circuitBreaker.toPolicy(prefix);
            try {
                return new ResiliencePolicy(timeout, retryPolicy, circuitPolicy);
            } catch (IllegalArgumentException exception) {
                throw new IllegalArgumentException(prefix + "." + exception.getMessage());
            }
        }

        public Duration getTimeout() { return timeout; }
        public void setTimeout(Duration timeout) { this.timeout = timeout; }
        public RetryProperties getRetry() { return retry; }
        public void setRetry(RetryProperties retry) { this.retry = retry; }
        public CircuitBreakerProperties getCircuitBreaker() { return circuitBreaker; }
        public void setCircuitBreaker(CircuitBreakerProperties circuitBreaker) {
            this.circuitBreaker = circuitBreaker;
        }
    }

    public static class RetryProperties {
        private Integer maxAttempts;
        private Duration initialBackoff;
        private Duration maxBackoff;

        public RetryPolicy toPolicy(String resiliencePrefix) {
            String prefix = resiliencePrefix + ".retry";
            if (maxAttempts == null) {
                throw new IllegalArgumentException(prefix + ".max-attempts must be set");
            }
            if (initialBackoff == null) {
                throw new IllegalArgumentException(prefix + ".initial-backoff must be set");
            }
            if (maxBackoff == null) {
                throw new IllegalArgumentException(prefix + ".max-backoff must be set");
            }
            try {
                return new RetryPolicy(maxAttempts, initialBackoff, maxBackoff);
            } catch (IllegalArgumentException exception) {
                throw new IllegalArgumentException(prefix + "." + exception.getMessage());
            }
        }

        public Integer getMaxAttempts() { return maxAttempts; }
        public void setMaxAttempts(Integer maxAttempts) { this.maxAttempts = maxAttempts; }
        public Duration getInitialBackoff() { return initialBackoff; }
        public void setInitialBackoff(Duration initialBackoff) { this.initialBackoff = initialBackoff; }
        public Duration getMaxBackoff() { return maxBackoff; }
        public void setMaxBackoff(Duration maxBackoff) { this.maxBackoff = maxBackoff; }
    }

    public static class CircuitBreakerProperties {
        private Integer slidingWindowSize;
        private Integer minimumCalls;
        private Integer failureRateThreshold;
        private Duration waitDurationInOpenState;
        private Integer permittedCallsInHalfOpen;

        public CircuitBreakerPolicy toPolicy(String resiliencePrefix) {
            String prefix = resiliencePrefix + ".circuit-breaker";
            if (slidingWindowSize == null) {
                throw new IllegalArgumentException(prefix + ".sliding-window-size must be set");
            }
            if (minimumCalls == null) {
                throw new IllegalArgumentException(prefix + ".minimum-calls must be set");
            }
            if (failureRateThreshold == null) {
                throw new IllegalArgumentException(prefix + ".failure-rate-threshold must be set");
            }
            if (waitDurationInOpenState == null) {
                throw new IllegalArgumentException(prefix + ".wait-duration-in-open-state must be set");
            }
            if (permittedCallsInHalfOpen == null) {
                throw new IllegalArgumentException(prefix + ".permitted-calls-in-half-open must be set");
            }
            try {
                return new CircuitBreakerPolicy(slidingWindowSize, minimumCalls, failureRateThreshold,
                        waitDurationInOpenState, permittedCallsInHalfOpen);
            } catch (IllegalArgumentException exception) {
                throw new IllegalArgumentException(prefix + "." + exception.getMessage());
            }
        }

        public Integer getSlidingWindowSize() { return slidingWindowSize; }
        public void setSlidingWindowSize(Integer slidingWindowSize) { this.slidingWindowSize = slidingWindowSize; }
        public Integer getMinimumCalls() { return minimumCalls; }
        public void setMinimumCalls(Integer minimumCalls) { this.minimumCalls = minimumCalls; }
        public Integer getFailureRateThreshold() { return failureRateThreshold; }
        public void setFailureRateThreshold(Integer failureRateThreshold) {
            this.failureRateThreshold = failureRateThreshold;
        }
        public Duration getWaitDurationInOpenState() { return waitDurationInOpenState; }
        public void setWaitDurationInOpenState(Duration waitDurationInOpenState) {
            this.waitDurationInOpenState = waitDurationInOpenState;
        }
        public Integer getPermittedCallsInHalfOpen() { return permittedCallsInHalfOpen; }
        public void setPermittedCallsInHalfOpen(Integer permittedCallsInHalfOpen) {
            this.permittedCallsInHalfOpen = permittedCallsInHalfOpen;
        }
    }

    public static class RateLimitProperties {
        private Integer capacity;
        private Integer refillTokens;
        private Duration refillPeriod;
        private String dimension;

        public RateLimitPolicy toPolicy(String routePrefix) {
            String prefix = routePrefix + ".rate-limit";
            if (capacity == null) {
                throw new IllegalArgumentException(prefix + ".capacity must be set");
            }
            if (refillTokens == null) {
                throw new IllegalArgumentException(prefix + ".refill-tokens must be set");
            }
            if (refillPeriod == null) {
                throw new IllegalArgumentException(prefix + ".refill-period must be set");
            }
            if (dimension == null || dimension.isBlank()) {
                throw new IllegalArgumentException(
                        prefix + ".dimension must be ROUTE, API_KEY, OWNER or CLIENT_IP");
            }
            RateLimitDimension parsed;
            try {
                parsed = RateLimitDimension.valueOf(dimension);
            } catch (IllegalArgumentException exception) {
                throw new IllegalArgumentException(prefix + ".dimension must be ROUTE, API_KEY, OWNER or CLIENT_IP");
            }
            try {
                return new RateLimitPolicy(capacity, refillTokens, refillPeriod, parsed);
            } catch (IllegalArgumentException exception) {
                throw new IllegalArgumentException(prefix + "." + exception.getMessage());
            }
        }

        public Integer getCapacity() { return capacity; }
        public void setCapacity(Integer capacity) { this.capacity = capacity; }
        public Integer getRefillTokens() { return refillTokens; }
        public void setRefillTokens(Integer refillTokens) { this.refillTokens = refillTokens; }
        public Duration getRefillPeriod() { return refillPeriod; }
        public void setRefillPeriod(Duration refillPeriod) { this.refillPeriod = refillPeriod; }
        public String getDimension() { return dimension; }
        public void setDimension(String dimension) { this.dimension = dimension; }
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
