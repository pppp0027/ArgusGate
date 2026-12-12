package com.pppp.argusgate.core.gray;

import java.net.URI;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pppp.argusgate.core.config.GatewayConfigCompiler;
import com.pppp.argusgate.core.config.GatewayConfigSnapshot;
import com.pppp.argusgate.core.error.GatewayErrors;
import com.pppp.argusgate.core.filter.FilterChain;
import com.pppp.argusgate.core.observability.GatewayMetrics;
import com.pppp.argusgate.core.request.GatewayRequest;
import com.pppp.argusgate.core.request.GatewayResponse;
import com.pppp.argusgate.core.request.RequestContext;
import com.pppp.argusgate.core.route.RouteMatch;
import com.pppp.argusgate.model.auth.ApiKey;
import com.pppp.argusgate.model.auth.ApiKeyIdentity;
import com.pppp.argusgate.model.config.GatewayConfigCandidate;
import com.pppp.argusgate.model.route.AuthPolicy;
import com.pppp.argusgate.model.route.GrayKey;
import com.pppp.argusgate.model.route.GrayPolicy;
import com.pppp.argusgate.model.route.Route;
import com.pppp.argusgate.model.route.UpstreamTarget;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class GrayRoutingFilterTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void routesWithoutGrayPolicyKeepNeutralState() {
        RequestContext context = context(route(null), Map.of());
        List<String> decisions = new ArrayList<>();

        execute(context, decisions);

        assertThat(context.grayCohort()).isEqualTo(GrayCohort.NONE);
        assertThat(context.grayVersion()).isNull();
        assertThat(context.grayFallback()).isFalse();
        assertThat(decisions).isEmpty();
    }

    @Test
    void knownBucketsSelectCandidateOrBaselineAtFivePercent() {
        GrayPolicy policy = new GrayPolicy("v1", "v2", 500, GrayKey.HEADER, "X-User-Id");

        RequestContext candidate = context(route(policy), Map.of("x-user-id", List.of("u17")));
        execute(candidate, new ArrayList<>());
        assertThat(candidate.grayCohort()).isEqualTo(GrayCohort.CANDIDATE);
        assertThat(candidate.grayVersion()).isNull();
        assertThat(candidate.grayFallback()).isFalse();

        RequestContext baseline = context(route(policy), Map.of("X-User-Id", List.of("u0")));
        execute(baseline, new ArrayList<>());
        assertThat(baseline.grayCohort()).isEqualTo(GrayCohort.BASELINE);
        assertThat(baseline.grayVersion()).isNull();
    }

    @Test
    void zeroAndTenThousandBasisPointsAreTotal() {
        GrayPolicy none = new GrayPolicy("v1", "v2", 0, GrayKey.HEADER, "X-User-Id");
        RequestContext baseline = context(route(none), Map.of("X-User-Id", List.of("u17")));
        execute(baseline, new ArrayList<>());
        assertThat(baseline.grayCohort()).isEqualTo(GrayCohort.BASELINE);

        GrayPolicy all = new GrayPolicy("v1", "v2", 10_000, GrayKey.HEADER, "X-User-Id");
        RequestContext candidate = context(route(all), Map.of("X-User-Id", List.of("u0")));
        execute(candidate, new ArrayList<>());
        assertThat(candidate.grayCohort()).isEqualTo(GrayCohort.CANDIDATE);
    }

    @Test
    void missingEmptyMultipleOversizedAndControlHeaderValuesGoBaseline() {
        GrayPolicy policy = new GrayPolicy("v1", "v2", 10_000, GrayKey.HEADER, "X-User-Id");

        assertHeaderDecision(policy, Map.of(), GrayCohort.BASELINE, "key_missing");
        assertHeaderDecision(policy, Map.of("X-User-Id", List.of("")), GrayCohort.BASELINE, "key_missing");
        assertHeaderDecision(policy, Map.of("X-User-Id", List.of("a", "b")), GrayCohort.BASELINE,
                "header_multiple");
        assertHeaderDecision(policy, Map.of("X-User-Id", List.of("x".repeat(1025))), GrayCohort.BASELINE,
                "header_too_long");
        assertHeaderDecision(policy, Map.of("X-User-Id", List.of("a\u0001b")), GrayCohort.BASELINE,
                "key_invalid");
        assertHeaderDecision(policy, Map.of("X-User-Id", List.of("x".repeat(1024))), GrayCohort.CANDIDATE,
                "bucket");
    }

    @Test
    void identityKeysUseAuthenticatedApiKeyIdAndOwner() {
        GrayPolicy keyPolicy = new GrayPolicy("v1", "v2", 10_000, GrayKey.API_KEY_ID);
        RequestContext byKey = context(route(AuthPolicy.API_KEY, keyPolicy), Map.of());
        byKey.identity(new ApiKeyIdentity("key-1", "team-a"));
        execute(byKey, new ArrayList<>());
        assertThat(byKey.grayCohort()).isEqualTo(GrayCohort.CANDIDATE);

        GrayPolicy ownerPolicy = new GrayPolicy("v1", "v2", 10_000, GrayKey.OWNER);
        RequestContext byOwner = context(route(AuthPolicy.API_KEY, ownerPolicy), Map.of());
        byOwner.identity(new ApiKeyIdentity("key-1", "team-a"));
        execute(byOwner, new ArrayList<>());
        assertThat(byOwner.grayCohort()).isEqualTo(GrayCohort.CANDIDATE);

        RequestContext missing = context(route(AuthPolicy.API_KEY, ownerPolicy), Map.of());
        List<String> decisions = new ArrayList<>();
        execute(missing, decisions);
        assertThat(missing.grayCohort()).isEqualTo(GrayCohort.BASELINE);
        assertThat(decisions).containsExactly("baseline:identity_missing");
    }

    @Test
    void headerKeysAreAllowedForUnauthenticatedRoutes() {
        GrayPolicy policy = new GrayPolicy("v1", "v2", 10_000, GrayKey.HEADER, "X-User-Id");
        RequestContext context = context(route(AuthPolicy.NONE, policy), Map.of("X-User-Id", List.of("u0")));
        execute(context, new ArrayList<>());
        assertThat(context.grayCohort()).isEqualTo(GrayCohort.CANDIDATE);
    }

    private static void assertHeaderDecision(GrayPolicy policy, Map<String, List<String>> headers,
                                             GrayCohort cohort, String reason) {
        RequestContext context = context(route(policy), headers);
        List<String> decisions = new ArrayList<>();
        execute(context, decisions);
        assertThat(context.grayCohort()).isEqualTo(cohort);
        assertThat(decisions).containsExactly(cohort.logValue() + ":" + reason);
    }

    private static void execute(RequestContext context, List<String> decisions) {
        GatewayMetrics metrics = new GatewayMetrics() {
            @Override
            public void grayDecision(String route, String cohort, String reason) {
                decisions.add(cohort + ":" + reason);
            }
        };
        GrayRoutingFilter filter = new GrayRoutingFilter(metrics);
        FilterChain chain = new FilterChain(List.of(filter),
                ignored -> CompletableFuture.completedFuture(new GatewayResponse(200, Map.of(), new byte[0])),
                new GatewayErrors(MAPPER));
        chain.execute(context).join();
    }

    private static RequestContext context(Route route, Map<String, List<String>> headers) {
        List<ApiKey> keys = route.authPolicy() == AuthPolicy.API_KEY
                ? List.of(new ApiKey("key-1", "team-a", "a".repeat(64), ApiKey.Status.ACTIVE, null,
                        Set.of("demo")))
                : List.of();
        GatewayConfigSnapshot snapshot = new GatewayConfigCompiler(Clock.systemUTC(),
                new com.pppp.argusgate.model.config.GatewayConfigCapabilities(true, false))
                .compile(new GatewayConfigCandidate(List.of(route), keys), 1);
        GatewayRequest request = new GatewayRequest("GET", URI.create("/api/echo"), new LinkedHashMap<>(headers),
                new byte[0], "198.51.100.7", "trace");
        RequestContext context = new RequestContext(request, snapshot);
        context.routeMatch(new RouteMatch(route, "/api/echo"));
        return context;
    }

    private static Route route(GrayPolicy gray) {
        return route(AuthPolicy.NONE, gray);
    }

    private static Route route(AuthPolicy auth, GrayPolicy gray) {
        return new Route("demo", "/api/**", Set.of("GET"), new UpstreamTarget.Service("demo-provider", ""),
                0, auth, null, null, gray);
    }
}
