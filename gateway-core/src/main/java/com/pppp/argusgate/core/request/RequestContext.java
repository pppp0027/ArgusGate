package com.pppp.argusgate.core.request;

import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletionStage;

import com.pppp.argusgate.core.auth.ApiKeyAuthenticator;
import com.pppp.argusgate.core.config.GatewayConfigSnapshot;
import com.pppp.argusgate.core.error.GatewayErrorCode;
import com.pppp.argusgate.core.gray.GrayCohort;
import com.pppp.argusgate.core.ratelimit.RateLimitOutcome;
import com.pppp.argusgate.core.resilience.CircuitOutcome;
import com.pppp.argusgate.core.resilience.CircuitState;
import com.pppp.argusgate.core.route.RouteMatch;
import com.pppp.argusgate.core.stream.CancellationSource;
import com.pppp.argusgate.model.auth.ApiKeyIdentity;
import com.pppp.argusgate.model.route.RateLimitDimension;
import com.pppp.argusgate.model.route.UpstreamTarget;

/**
 * Per-request data. Its monitor orders settlement/cancellation state transitions and terminal
 * attempt dispatch/health updates; result propagation, access logging, and other external
 * callbacks must run outside this monitor after ownership has been claimed.
 */
public final class RequestContext {

    private enum SettlementState {
        ACTIVE,
        SETTLED,
        CANCELLED
    }

    private final GatewayRequest request;
    private final GatewayErrorCode rejection;
    private final long startedNanos = System.nanoTime();
    private RouteMatch routeMatch;
    private ApiKeyIdentity identity;
    private Set<String> allowedRoutes = Set.of();
    private GatewayErrorCode errorCode;
    private ApiKeyAuthenticator.Failure authFailure;
    private String upstreamService;
    private volatile String upstreamInstance;
    private RateLimitOutcome rateLimitOutcome = RateLimitOutcome.NOT_APPLICABLE;
    private RateLimitDimension rateLimitDimension;
    private Long rateLimitRemaining;
    private Map<String, String> rateLimitResponseHeaders;
    private volatile SettlementState settlementState = SettlementState.ACTIVE;
    private volatile CancellationSource cancellationSource = CancellationSource.UNSPECIFIED;
    private volatile int upstreamAttempts;
    private volatile CircuitState circuitState = CircuitState.DISABLED;
    private volatile CircuitOutcome circuitOutcome = CircuitOutcome.NOT_APPLICABLE;
    private volatile GrayCohort grayCohort = GrayCohort.NONE;
    private volatile String grayVersion;
    private volatile boolean grayFallback;
    private volatile CompletionStage<String> llmLogFields;

    private final GatewayConfigSnapshot snapshot;

    public RequestContext(GatewayRequest request, GatewayConfigSnapshot snapshot) {
        this(request, null, snapshot);
    }

    public RequestContext(GatewayRequest request, GatewayErrorCode rejection, GatewayConfigSnapshot snapshot) {
        this.request = request;
        this.rejection = rejection;
        this.snapshot = Objects.requireNonNull(snapshot);
    }

    public GatewayConfigSnapshot snapshot() { return snapshot; }
    public boolean cancelled() { return settlementState == SettlementState.CANCELLED; }
    public boolean settled() { return settlementState == SettlementState.SETTLED; }

    /** Must be called while holding this context's monitor. */
    public boolean claimCancel() {
        return claimCancel(CancellationSource.UNSPECIFIED);
    }

    /**
     * Claims cancellation once. The first cancellation cause wins and is never overwritten by a
     * later disconnect or shutdown callback. Must be called while holding this context's monitor.
     */
    public boolean claimCancel(CancellationSource source) {
        if (settlementState == SettlementState.SETTLED) {
            return false;
        }
        if (settlementState == SettlementState.ACTIVE) {
            settlementState = SettlementState.CANCELLED;
            cancellationSource = source == null ? CancellationSource.UNSPECIFIED : source;
        }
        return true;
    }

    public CancellationSource cancellationSource() {
        return cancellationSource;
    }

    /** Must be called while holding this context's monitor. */
    public boolean claimSettlement() {
        if (settlementState == SettlementState.CANCELLED) {
            return false;
        }
        settlementState = SettlementState.SETTLED;
        return true;
    }
    public GatewayRequest request() { return request; }
    public String traceId() { return request.traceId(); }
    public GatewayErrorCode rejection() { return rejection; }
    public long elapsedMillis() { return (System.nanoTime() - startedNanos) / 1_000_000; }
    public long elapsedNanos() { return System.nanoTime() - startedNanos; }
    public RouteMatch routeMatch() { return routeMatch; }
    public void routeMatch(RouteMatch routeMatch) { this.routeMatch = routeMatch; }
    public boolean llmRoute() {
        return routeMatch != null && (routeMatch.route().target() instanceof UpstreamTarget.Llm
                || routeMatch.route().target() instanceof UpstreamTarget.LlmCatalog);
    }
    public Set<String> allowedRoutes() { return allowedRoutes; }
    public void allowedRoutes(Set<String> routes) {
        this.allowedRoutes = routes == null ? Set.of() : Set.copyOf(routes);
    }
    public CompletionStage<String> llmLogFields() { return llmLogFields; }
    public void llmLogFields(CompletionStage<String> fields) { this.llmLogFields = fields; }
    public long elapsedAt(long nanos) { return nanos - startedNanos; }
    public ApiKeyIdentity identity() { return identity; }
    public void identity(ApiKeyIdentity identity) { this.identity = identity; }
    public GatewayErrorCode errorCode() { return errorCode; }
    public void errorCode(GatewayErrorCode errorCode) { this.errorCode = errorCode; }
    public ApiKeyAuthenticator.Failure authFailure() { return authFailure; }
    public void authFailure(ApiKeyAuthenticator.Failure authFailure) { this.authFailure = authFailure; }
    public String upstreamService() { return upstreamService == null ? "-" : upstreamService; }
    public void upstreamService(String service) { upstreamService = service; }
    public String upstreamInstance() { return upstreamInstance == null ? "-" : upstreamInstance; }
    public void upstreamInstance(String instanceId) { upstreamInstance = instanceId; }
    public RateLimitOutcome rateLimitOutcome() { return rateLimitOutcome; }
    public void rateLimitOutcome(RateLimitOutcome outcome) { rateLimitOutcome = outcome; }
    public RateLimitDimension rateLimitDimension() { return rateLimitDimension; }
    public void rateLimitDimension(RateLimitDimension dimension) { rateLimitDimension = dimension; }
    public Long rateLimitRemaining() { return rateLimitRemaining; }
    public void rateLimitRemaining(Long remaining) { rateLimitRemaining = remaining; }
    public Map<String, String> rateLimitResponseHeaders() { return rateLimitResponseHeaders; }
    public void rateLimitResponseHeaders(Map<String, String> headers) {
        rateLimitResponseHeaders = headers == null ? null : Map.copyOf(headers);
    }
    public int upstreamAttempts() { return upstreamAttempts; }
    public void upstreamAttempts(int attempts) { upstreamAttempts = attempts; }
    public CircuitState circuitState() { return circuitState; }
    public void circuitState(CircuitState state) {
        circuitState = state == null ? CircuitState.DISABLED : state;
    }
    public CircuitOutcome circuitOutcome() { return circuitOutcome; }
    public void circuitOutcome(CircuitOutcome outcome) {
        circuitOutcome = outcome == null ? CircuitOutcome.NOT_APPLICABLE : outcome;
    }
    public GrayCohort grayCohort() { return grayCohort; }
    public void grayCohort(GrayCohort cohort) {
        grayCohort = cohort == null ? GrayCohort.NONE : cohort;
    }
    public String grayVersion() { return grayVersion; }
    public void grayVersion(String version) { grayVersion = version; }
    public boolean grayFallback() { return grayFallback; }
    public void grayFallback(boolean fallback) { grayFallback = fallback; }

    /** Cohort of an actual upstream attempt, after any fallback has been applied. */
    public String grayAttemptCohort() {
        if (grayCohort == GrayCohort.NONE) {
            return "none";
        }
        return grayCohort == GrayCohort.BASELINE || grayFallback ? "baseline" : "candidate";
    }
}
