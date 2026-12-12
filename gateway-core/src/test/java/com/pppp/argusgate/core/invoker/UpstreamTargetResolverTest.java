package com.pppp.argusgate.core.invoker;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;

import com.pppp.argusgate.core.config.GatewayConfigStore;
import com.pppp.argusgate.core.gray.GrayCohort;
import com.pppp.argusgate.core.gray.GrayReason;
import com.pppp.argusgate.core.registry.InstanceHealthSettings;
import com.pppp.argusgate.core.registry.ServiceDirectory;
import com.pppp.argusgate.core.registry.ServiceVersionStatus;
import com.pppp.argusgate.core.registry.UpstreamInstance;
import com.pppp.argusgate.core.request.GatewayRequest;
import com.pppp.argusgate.core.request.RequestContext;
import com.pppp.argusgate.core.resilience.AttemptOutcome;
import com.pppp.argusgate.model.config.GatewayConfigCandidate;
import com.pppp.argusgate.model.config.GatewayConfigCapabilities;
import com.pppp.argusgate.model.route.AuthPolicy;
import com.pppp.argusgate.model.route.GrayFallback;
import com.pppp.argusgate.model.route.GrayKey;
import com.pppp.argusgate.model.route.GrayPolicy;
import com.pppp.argusgate.model.route.Route;
import com.pppp.argusgate.model.route.UpstreamTarget;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class UpstreamTargetResolverTest {

    @Test
    void staticTargetNeedsNoDirectoryAndKeepsLogPlaceholders() {
        Route route = route("static", "http://localhost:8082/base");
        RequestContext context = context(route);

        ResolvedTarget resolved = selected(new UpstreamTargetResolver(null)
                .resolveForAttempt(route, context, Set.of(), Instant.EPOCH)).target();

        assertThat(resolved.base().toString()).isEqualTo("http://localhost:8082/base");
        assertThat(resolved.instance()).isNull();
        assertThat(resolved.selection()).isNull();
        assertThat(context.upstreamService()).isEqualTo("-");
        assertThat(context.upstreamInstance()).isEqualTo("-");
    }

    @Test
    void serviceTargetSelectsOneInstanceButDefersInstanceLoggingUntilDispatch() {
        Route route = route("demo", "lb://demo-provider/base");
        ServiceDirectory directory = new ServiceDirectory();
        directory.replace("demo-provider", List.of(
                new UpstreamInstance("demo-provider", "demo-1", "127.0.0.1", 8082, 1, true, true, "http")));
        RequestContext context = context(route);

        ResolvedTarget resolved = selected(new UpstreamTargetResolver(directory)
                .resolveForAttempt(route, context, Set.of(), Instant.EPOCH)).target();

        assertThat(resolved.base().toString()).isEqualTo("http://127.0.0.1:8082/base");
        assertThat(resolved.instance().instanceId()).isEqualTo("demo-1");
        assertThat(resolved.selection().instance()).isEqualTo(resolved.instance());
        assertThat(context.upstreamService()).isEqualTo("demo-provider");
        assertThat(context.upstreamInstance()).isEqualTo("-");
        assertThat(context.upstreamAttempts()).isZero();
    }

    @Test
    void serviceTargetPreservesEscapedBasePathInsteadOfEncodingItAgain() {
        Route route = route("demo", "lb://demo-provider/base%20x");
        ServiceDirectory directory = new ServiceDirectory();
        directory.replace("demo-provider", List.of(
                new UpstreamInstance("demo-provider", "demo-1", "127.0.0.1", 8082, 1, true, true, "http")));

        URI resolved = selected(new UpstreamTargetResolver(directory)
                .resolveForAttempt(route, context(route), Set.of(), Instant.EPOCH)).target().base();

        assertThat(resolved.toString()).isEqualTo("http://127.0.0.1:8082/base%20x");
        assertThat(resolved.getRawPath()).isEqualTo("/base%20x");
    }

    @Test
    void serviceTargetUsesTheSelectedInstanceSchemeIncludingHttps() {
        Route route = route("demo", "lb://demo-provider/base");
        ServiceDirectory directory = new ServiceDirectory();
        directory.replace("demo-provider", List.of(
                new UpstreamInstance("demo-provider", "demo-1", "127.0.0.1", 8443, 1, true, true, "https")));

        URI resolved = selected(new UpstreamTargetResolver(directory)
                .resolveForAttempt(route, context(route), Set.of(), Instant.EPOCH)).target().base();

        assertThat(resolved.toString()).isEqualTo("https://127.0.0.1:8443/base");
    }

    @Test
    void serviceTargetWithoutSelectableInstanceReturnsEmptyForOrchestratorButKeepsServiceForLogging() {
        Route route = route("demo", "lb://demo-provider");
        RequestContext context = context(route);

        assertThat(new UpstreamTargetResolver(new ServiceDirectory())
                .resolveForAttempt(route, context, Set.of(), Instant.EPOCH))
                .isInstanceOf(UpstreamResolution.NoInstance.class);
        assertThat(context.upstreamService()).isEqualTo("demo-provider");
        assertThat(context.upstreamInstance()).isEqualTo("-");
        assertThat(context.upstreamAttempts()).isZero();

        assertThat(new UpstreamTargetResolver(null)
                .resolveForAttempt(route, context, Set.of(), Instant.EPOCH))
                .isInstanceOf(UpstreamResolution.NoInstance.class);
    }

    @Test
    void serviceTargetExcludesAlreadyAttemptedInstancesWithoutChangingLastDispatchedInstance() {
        Route route = route("demo", "lb://demo-provider");
        ServiceDirectory directory = new ServiceDirectory();
        directory.replace("demo-provider", List.of(
                new UpstreamInstance("demo-provider", "demo-1", "127.0.0.1", 8082, 1, true, true, "http"),
                new UpstreamInstance("demo-provider", "demo-2", "127.0.0.1", 8083, 1, true, true, "http")));
        RequestContext context = context(route);
        context.upstreamInstance("demo-1");
        UpstreamTargetResolver resolver = new UpstreamTargetResolver(directory);

        ResolvedTarget resolved = selected(resolver.resolveForAttempt(
                route, context, Set.of("demo-1"), Instant.EPOCH)).target();

        assertThat(resolved.instance().instanceId()).isEqualTo("demo-2");
        assertThat(context.upstreamInstance()).isEqualTo("demo-1");
        assertThat(resolver.resolveForAttempt(route, context, Set.of("demo-1", "demo-2"), Instant.EPOCH))
                .isInstanceOf(UpstreamResolution.NoInstance.class);
        assertThat(context.upstreamInstance()).isEqualTo("demo-1");
    }

    @Test
    void grayCandidateSelectionDoesNotCommitBeforeDispatch() {
        Route route = grayRoute(GrayFallback.BASELINE);
        ServiceDirectory directory = new ServiceDirectory();
        directory.replace("demo-provider", List.of(
                instance("v1-1", 8082, "http", "v1"),
                instance("v2-1", 8083, "http", "v2")));
        RequestContext context = context(route);
        context.grayCohort(GrayCohort.CANDIDATE);

        ResolvedTarget resolved = selected(new UpstreamTargetResolver(directory)
                .resolveForAttempt(route, context, Set.of(), Instant.EPOCH)).target();

        assertThat(resolved.instance().instanceId()).isEqualTo("v2-1");
        assertThat(resolved.instance().serviceVersion()).isEqualTo("v2");
        assertThat(context.grayVersion()).isNull();
        assertThat(context.grayFallback()).isFalse();
    }

    @Test
    void interleavedGrayAndOrdinaryRoutesKeepIndependentWeightedSequences() {
        Route gray = grayRoute(GrayFallback.FAIL);
        Route ordinary = route("all", "lb://demo-provider");
        ServiceDirectory directory = new ServiceDirectory();
        List<UpstreamInstance> instances = List.of(
                new UpstreamInstance("demo-provider", "a", "127.0.0.1", 8081, 2, true, true,
                        "http", ServiceVersionStatus.VALID, "v2"),
                instance("b", 8082, "http", "v2"), instance("c", 8083, "http", "v1"));
        directory.replace("demo-provider", instances);
        UpstreamTargetResolver resolver = new UpstreamTargetResolver(directory);
        for (int i = 0; i < 12; i++) {
            if (i == 5) {
                directory.replace("demo-provider", instances);
            }
            RequestContext candidate = context(gray);
            candidate.grayCohort(GrayCohort.CANDIDATE);
            assertThat(selected(resolver.resolveForAttempt(gray, candidate, Set.of(), Instant.EPOCH))
                    .target().instance().instanceId()).isEqualTo(List.of("a", "b", "a").get(i % 3));
            assertThat(selected(resolver.resolveForAttempt(ordinary, context(ordinary), Set.of(), Instant.EPOCH))
                    .target().instance().instanceId()).isEqualTo(List.of("a", "b", "c", "a").get(i % 4));
        }
    }

    @Test
    void recoveryProbesAreVersionScopedAndSharedWithOrdinaryRoutes() {
        Clock clock = Clock.fixed(Instant.EPOCH, ZoneOffset.UTC);
        ServiceDirectory directory = new ServiceDirectory(
                new InstanceHealthSettings(1,
                        Duration.ofSeconds(1), Duration.ofSeconds(5)), clock);
        directory.replace("demo-provider", List.of(
                instance("a", 8081, "http", "v1"), instance("b", 8082, "http", "v2")));
        for (int i = 0; i < 2; i++) {
            var selection = directory.selectForAttempt("demo-provider", Set.of(), clock.instant()).orElseThrow();
            directory.recordAttempt(selection, AttemptOutcome.FAILURE);
        }
        Route gray = grayRoute(GrayFallback.FAIL);
        UpstreamTargetResolver resolver = new UpstreamTargetResolver(directory);
        Instant due = clock.instant().plusSeconds(2);
        for (GrayCohort cohort : List.of(GrayCohort.CANDIDATE, GrayCohort.BASELINE)) {
            RequestContext request = context(gray);
            request.grayCohort(cohort);
            var probe = selected(resolver.resolveForAttempt(gray, request, Set.of(), due)).target().selection();
            assertThat(probe.probe()).isTrue();
            assertThat(probe.instance().serviceVersion()).isEqualTo(cohort == GrayCohort.CANDIDATE ? "v2" : "v1");
        }
        assertThat(directory.selectForAttempt("demo-provider", Set.of(), due)).isEmpty();
    }

    @Test
    void missingCandidateProposesBaselineWithoutCommittingTheFallback() {
        Route route = grayRoute(GrayFallback.BASELINE);
        ServiceDirectory directory = new ServiceDirectory();
        directory.replace("demo-provider", List.of(instance("v1-1", 8082, "http", "v1")));
        RequestContext context = context(route);
        context.grayCohort(GrayCohort.CANDIDATE);

        UpstreamResolution.Selected result = selected(new UpstreamTargetResolver(directory)
                .resolveForAttempt(route, context, Set.of(), Instant.EPOCH));

        assertThat(result.target().instance().instanceId()).isEqualTo("v1-1");
        assertThat(result.fallbackReason()).isEqualTo(GrayReason.CANDIDATE_UNAVAILABLE);
        assertThat(context.grayVersion()).isNull();
        assertThat(context.grayFallback()).isFalse();
    }

    @Test
    void failPolicyReportsCandidateUnavailableOrExhausted() {
        Route route = grayRoute(GrayFallback.FAIL);
        ServiceDirectory directory = new ServiceDirectory();
        directory.replace("demo-provider", List.of(instance("v1-1", 8082, "http", "v1")));
        RequestContext fresh = context(route);
        fresh.grayCohort(GrayCohort.CANDIDATE);

        UpstreamResolution first = new UpstreamTargetResolver(directory)
                .resolveForAttempt(route, fresh, Set.of(), Instant.EPOCH);
        assertThat(first).isInstanceOfSatisfying(UpstreamResolution.GrayUnavailable.class,
                unavailable -> assertThat(unavailable.reason()).isEqualTo(GrayReason.CANDIDATE_UNAVAILABLE));

        RequestContext retried = context(route);
        retried.grayCohort(GrayCohort.CANDIDATE);
        retried.upstreamAttempts(1);
        UpstreamResolution later = new UpstreamTargetResolver(directory)
                .resolveForAttempt(route, retried, Set.of(), Instant.EPOCH);
        assertThat(later).isInstanceOfSatisfying(UpstreamResolution.GrayUnavailable.class,
                unavailable -> assertThat(unavailable.reason()).isEqualTo(GrayReason.CANDIDATE_EXHAUSTED));
    }

    @Test
    void baselineRequestsNeverSpillIntoTheCandidateVersion() {
        Route route = grayRoute(GrayFallback.BASELINE);
        ServiceDirectory directory = new ServiceDirectory();
        directory.replace("demo-provider", List.of(instance("v2-1", 8083, "http", "v2")));
        RequestContext context = context(route);
        context.grayCohort(GrayCohort.BASELINE);

        UpstreamResolution result = new UpstreamTargetResolver(directory)
                .resolveForAttempt(route, context, Set.of(), Instant.EPOCH);

        assertThat(result).isInstanceOfSatisfying(UpstreamResolution.GrayUnavailable.class,
                unavailable -> assertThat(unavailable.reason()).isEqualTo(GrayReason.BASELINE_UNAVAILABLE));
        assertThat(context.grayFallback()).isFalse();
    }

    @Test
    void candidateWithoutAnyUsableBaselineFailsEvenWhenFallbackIsBaseline() {
        Route route = grayRoute(GrayFallback.BASELINE);
        ServiceDirectory directory = new ServiceDirectory();
        directory.replace("demo-provider", List.of(instance("other-1", 8084, "http", "v9")));
        RequestContext context = context(route);
        context.grayCohort(GrayCohort.CANDIDATE);

        UpstreamResolution result = new UpstreamTargetResolver(directory)
                .resolveForAttempt(route, context, Set.of(), Instant.EPOCH);

        assertThat(result).isInstanceOfSatisfying(UpstreamResolution.GrayUnavailable.class,
                unavailable -> assertThat(unavailable.reason()).isEqualTo(GrayReason.BASELINE_UNAVAILABLE));
    }

    @Test
    void protocolFilteringRunsBeforeVersionFiltering() {
        Route route = grayRoute(GrayFallback.BASELINE);
        ServiceDirectory directory = new ServiceDirectory();
        directory.replace("demo-provider", List.of(
                instance("v2-dubbo", 20882, "dubbo", "v2"),
                instance("v2-http", 8083, "http", "v2"),
                instance("v1-dubbo", 20881, "dubbo", "v1")));
        RequestContext candidate = context(route);
        candidate.grayCohort(GrayCohort.CANDIDATE);

        ResolvedTarget resolved = selected(new UpstreamTargetResolver(directory)
                .resolveForAttempt(route, candidate, Set.of(), Instant.EPOCH)).target();
        assertThat(resolved.instance().instanceId()).isEqualTo("v2-http");

        RequestContext baseline = context(route);
        baseline.grayCohort(GrayCohort.BASELINE);
        assertThat(new UpstreamTargetResolver(directory)
                .resolveForAttempt(route, baseline, Set.of(), Instant.EPOCH))
                .isInstanceOfSatisfying(UpstreamResolution.GrayUnavailable.class,
                        unavailable -> assertThat(unavailable.reason())
                                .isEqualTo(GrayReason.BASELINE_UNAVAILABLE));
    }

    @Test
    void dubboGrayRoutesMatchBothTheProtocolAndTheSelectedVersion() {
        Route route = new Route("rpc", "/rpc/**", Set.of("POST"),
                new UpstreamTarget.Dubbo("demo-dubbo", "com.example.EchoService", "echo",
                        List.of("java.lang.String"), "", "", true),
                0, AuthPolicy.NONE, null, null,
                new GrayPolicy("v1", "v2", 5000, GrayKey.HEADER, "X-User-Id", GrayFallback.BASELINE));
        ServiceDirectory directory = new ServiceDirectory();
        directory.replace("demo-dubbo", List.of(
                instance("demo-dubbo", "v1-1", 20881, "dubbo", "v1"),
                instance("demo-dubbo", "v2-http", 8083, "http", "v2"),
                instance("demo-dubbo", "v2-1", 20882, "dubbo", "v2")));
        RequestContext context = context(route, new GatewayConfigCapabilities(
                true, false, true));
        context.grayCohort(GrayCohort.CANDIDATE);

        ResolvedTarget resolved = selected(new UpstreamTargetResolver(directory)
                .resolveForAttempt(route, context, Set.of(), Instant.EPOCH)).target();

        assertThat(resolved.instance().instanceId()).isEqualTo("v2-1");
        assertThat(resolved.base()).isNull();
    }

    @Test
    void unversionedInstancesRemainEligibleForNonGrayRoutes() {
        Route route = route("demo", "lb://demo-provider");
        ServiceDirectory directory = new ServiceDirectory();
        directory.replace("demo-provider", List.of(
                new UpstreamInstance("demo-provider", "plain", "127.0.0.1", 8085, 1, true, true, "http")));
        RequestContext context = context(route);

        ResolvedTarget resolved = selected(new UpstreamTargetResolver(directory)
                .resolveForAttempt(route, context, Set.of(), Instant.EPOCH)).target();

        assertThat(resolved.instance().instanceId()).isEqualTo("plain");
        assertThat(context.grayCohort()).isEqualTo(GrayCohort.NONE);
    }

    private static Route grayRoute(GrayFallback fallback) {
        return new Route("demo", "/api/**", Set.of("GET"), new UpstreamTarget.Service("demo-provider", ""),
                0, AuthPolicy.NONE, null, null,
                new GrayPolicy("v1", "v2", 5000, GrayKey.HEADER, "X-User-Id", fallback));
    }

    private static UpstreamInstance instance(String id, int port, String scheme, String version) {
        return instance("demo-provider", id, port, scheme, version);
    }

    private static UpstreamInstance instance(String service, String id, int port, String scheme,
                                             String version) {
        return new UpstreamInstance(service, id, "127.0.0.1", port, 1, true, true, scheme,
                ServiceVersionStatus.VALID, version);
    }

    private static UpstreamResolution.Selected selected(UpstreamResolution resolution) {
        return (UpstreamResolution.Selected) resolution;
    }

    private static Route route(String id, String upstream) {
        return new Route(id, "/api/**", Set.of("GET"), URI.create(upstream), 0, AuthPolicy.NONE);
    }

    private static RequestContext context(Route route) {
        return context(route, new GatewayConfigCapabilities(true, false));
    }

    private static RequestContext context(Route route,
                                          GatewayConfigCapabilities capabilities) {
        GatewayConfigStore store = new GatewayConfigStore(
                new GatewayConfigCandidate(List.of(route), List.of()), Clock.systemUTC(), capabilities, null);
        return new RequestContext(new GatewayRequest("GET", URI.create("/api/item"), java.util.Map.of(),
                new byte[0], "127.0.0.1", "trace"), store.current());
    }
}
