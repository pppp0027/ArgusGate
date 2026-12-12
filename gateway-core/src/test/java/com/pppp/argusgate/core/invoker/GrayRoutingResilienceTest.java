package com.pppp.argusgate.core.invoker;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import com.pppp.argusgate.core.config.GatewayConfigStore;
import com.pppp.argusgate.core.error.GatewayErrorCode;
import com.pppp.argusgate.core.error.GatewayErrors;
import com.pppp.argusgate.core.error.GatewayException;
import com.pppp.argusgate.core.gray.GrayCohort;
import com.pppp.argusgate.core.gray.GrayRoutingFilter;
import com.pppp.argusgate.core.observability.GatewayMetrics;
import com.pppp.argusgate.core.registry.InstanceHealthSettings;
import com.pppp.argusgate.core.registry.ServiceDirectory;
import com.pppp.argusgate.core.registry.ServiceVersionStatus;
import com.pppp.argusgate.core.registry.UpstreamInstance;
import com.pppp.argusgate.core.request.GatewayRequest;
import com.pppp.argusgate.core.request.GatewayResponse;
import com.pppp.argusgate.core.request.RequestContext;
import com.pppp.argusgate.core.resilience.AttemptFailureKind;
import com.pppp.argusgate.core.resilience.BackoffCalculator;
import com.pppp.argusgate.core.resilience.CircuitBreakerRegistry;
import com.pppp.argusgate.core.resilience.CircuitOutcome;
import com.pppp.argusgate.core.resilience.CircuitState;
import com.pppp.argusgate.core.resilience.DelayScheduler;
import com.pppp.argusgate.model.config.GatewayConfigCandidate;
import com.pppp.argusgate.model.config.GatewayConfigCapabilities;
import com.pppp.argusgate.model.route.AuthPolicy;
import com.pppp.argusgate.model.route.CircuitBreakerPolicy;
import com.pppp.argusgate.model.route.GrayFallback;
import com.pppp.argusgate.model.route.GrayKey;
import com.pppp.argusgate.model.route.GrayPolicy;
import com.pppp.argusgate.model.route.ResiliencePolicy;
import com.pppp.argusgate.model.route.RetryPolicy;
import com.pppp.argusgate.model.route.Route;
import com.pppp.argusgate.model.route.UpstreamTarget;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

class GrayRoutingResilienceTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2030-01-01T00:00:00Z"), ZoneOffset.UTC);

    @Test
    void candidateFailureWithNoRetryBudgetDoesNotFallbackToBaseline() {
        Fixture fixture = new Fixture(GrayFallback.BASELINE, 1);
        fixture.directory.replace("demo-provider", List.of(
                instance("v2-1", 8083, "v2"), instance("v1-1", 8082, "v1")));
        fixture.enqueue(failure());

        RequestContext context = fixture.context();
        context.grayCohort(GrayCohort.CANDIDATE);

        assertCode(fixture.execute(context), GatewayErrorCode.GATEWAY_TIMEOUT);
        assertThat(fixture.targets).extracting(target -> target.instance().instanceId())
                .containsExactly("v2-1");
        assertThat(context.upstreamAttempts()).isEqualTo(1);
        assertThat(context.grayFallback()).isFalse();
    }

    @Test
    void candidateExhaustionUsesTheRemainingRetryBudgetToFallBackToBaseline() {
        Fixture fixture = new Fixture(GrayFallback.BASELINE, 2);
        fixture.directory.replace("demo-provider", List.of(
                instance("v2-1", 8083, "v2"), instance("v1-1", 8082, "v1")));
        fixture.enqueue(failure(), CompletableFuture.completedFuture(
                new GatewayResponse(200, Map.of(), new byte[0])));

        RequestContext context = fixture.context();
        context.grayCohort(GrayCohort.CANDIDATE);

        GatewayResponse response = fixture.execute(context).join();

        assertThat(response.status()).isEqualTo(200);
        assertThat(fixture.targets).extracting(target -> target.instance().instanceId())
                .containsExactly("v2-1", "v1-1");
        assertThat(fixture.attemptCohorts).containsExactly("candidate", "baseline");
        assertThat(fixture.grayOutcomes).containsExactly("fallback:candidate_exhausted");
        assertThat(context.upstreamAttempts()).isEqualTo(2);
        assertThat(context.grayVersion()).isEqualTo("v1");
        assertThat(context.grayFallback()).isTrue();
    }

    @Test
    void failPolicyReturns503WithoutCallingAnything() {
        Fixture fixture = new Fixture(GrayFallback.FAIL, 2);
        fixture.directory.replace("demo-provider", List.of(instance("v1-1", 8082, "v1")));
        RequestContext context = fixture.context();
        context.grayCohort(GrayCohort.CANDIDATE);

        assertCode(fixture.execute(context), GatewayErrorCode.SERVICE_UNAVAILABLE);
        assertThat(fixture.targets).isEmpty();
        assertThat(fixture.grayOutcomes).containsExactly("failed:candidate_unavailable");
    }

    @Test
    void baselineUnavailableIs503AndNeverUsesTheCandidate() {
        Fixture fixture = new Fixture(GrayFallback.BASELINE, 2);
        fixture.directory.replace("demo-provider", List.of(instance("v2-1", 8083, "v2")));
        RequestContext context = fixture.context();
        context.grayCohort(GrayCohort.BASELINE);

        assertCode(fixture.execute(context), GatewayErrorCode.SERVICE_UNAVAILABLE);
        assertThat(fixture.targets).isEmpty();
        assertThat(fixture.grayOutcomes).containsExactly("failed:baseline_unavailable");
    }

    @Test
    void initialCandidateUnavailabilityUsesOneBaselineAttemptEvenWithMaxAttemptsOne() {
        Fixture fixture = new Fixture(GrayFallback.BASELINE, 1);
        fixture.directory.replace("demo-provider", List.of(instance("v1-1", 8082, "v1")));
        fixture.enqueue(CompletableFuture.completedFuture(new GatewayResponse(200, Map.of(), new byte[0])));
        RequestContext context = fixture.context();
        context.grayCohort(GrayCohort.CANDIDATE);

        assertThat(fixture.execute(context).join().status()).isEqualTo(200);
        assertThat(fixture.targets).extracting(target -> target.instance().instanceId())
                .containsExactly("v1-1");
        assertThat(fixture.attemptCohorts).containsExactly("baseline");
        assertThat(fixture.grayOutcomes).containsExactly("fallback:candidate_unavailable");
        assertThat(context.upstreamAttempts()).isEqualTo(1);
        assertThat(context.grayFallback()).isTrue();
    }

    @Test
    void exhaustedCandidateFailPolicyDoesNotOpenTheRouteCircuit() {
        Fixture fixture = new Fixture(GrayFallback.FAIL, 2);
        fixture.directory.replace("demo-provider", List.of(instance("a", 8081, "v2"), instance("b", 8082, "v1")));
        fixture.enqueue(failure());
        RequestContext request = fixture.context();
        request.grayCohort(GrayCohort.CANDIDATE);
        assertCode(fixture.execute(request), GatewayErrorCode.SERVICE_UNAVAILABLE);
        assertThat(request.circuitOutcome()).isEqualTo(CircuitOutcome.NOT_APPLICABLE);
        assertThat(fixture.circuits.state("demo")).contains(CircuitState.CLOSED);
        assertThat(fixture.directory.instanceCount("demo-provider", ServiceDirectory.InstanceState.EJECTED)).isOne();
        assertThat(fixture.grayOutcomes).containsExactly("failed:candidate_exhausted");
    }

    @Test
    void exhaustedBaselineKeepsTheLastActualFailure() {
        Fixture fixture = new Fixture(GrayFallback.BASELINE, 2);
        fixture.directory.replace("demo-provider", List.of(instance("a", 8081, "v1"), instance("b", 8082, "v2")));
        fixture.enqueue(failure());
        RequestContext request = fixture.context();
        request.grayCohort(GrayCohort.BASELINE);
        assertCode(fixture.execute(request), GatewayErrorCode.GATEWAY_TIMEOUT);
        assertThat(fixture.attemptCohorts).containsExactly("baseline");
        assertThat(request.circuitOutcome()).isEqualTo(CircuitOutcome.FAILURE);
        assertThat(fixture.grayOutcomes).isEmpty();
    }

    @Test
    void rejectedDispatchDoesNotCountAsFallbackOrAnActualVersion() {
        Fixture fixture = new Fixture(GrayFallback.BASELINE, 2);
        fixture.directory.replace("demo-provider", List.of(instance("a", 8081, "v1")));
        fixture.rejectBeforeStart = true;
        RequestContext request = fixture.context();
        assertCode(new GrayRoutingFilter(null).filter(request, () -> fixture.execute(request)),
                GatewayErrorCode.SERVICE_UNAVAILABLE);
        assertThat(request.grayCohort()).isEqualTo(GrayCohort.CANDIDATE);
        assertThat(request.upstreamAttempts()).isZero();
        assertThat(request.grayVersion()).isNull();
        assertThat(request.grayFallback()).isFalse();
        assertThat(fixture.grayOutcomes).isEmpty();
    }

    @Test
    void inFlightRetryKeepsItsSnapshotAndSpendsOnlyTheRemainingBudget() {
        Fixture fixture = new Fixture(GrayFallback.BASELINE, 3);
        fixture.directory.replace("demo-provider", List.of(instance("a", 8081, "v2"),
                instance("b", 8082, "v2"), instance("c", 8083, "v1")));
        var pending = new CompletableFuture<GatewayResponse>();
        var ok = CompletableFuture.completedFuture(new GatewayResponse(200, Map.of(), new byte[0]));
        fixture.enqueue(pending, ok, failure(), ok);
        GrayRoutingFilter filter = new GrayRoutingFilter(null);
        RequestContext old = fixture.context();
        var inFlight = filter.filter(old, () -> fixture.execute(old));
        fixture.store.update(Fixture.config(GrayFallback.FAIL, 3, 0));
        RequestContext fresh = fixture.context();
        assertThat(filter.filter(fresh, () -> fixture.execute(fresh)).join().status()).isEqualTo(200);
        assertThat(fresh.grayCohort()).isEqualTo(GrayCohort.BASELINE);
        fixture.elapsedNanos = Duration.ofMillis(750).toNanos();
        pending.complete(new GatewayResponse(502, Map.of(), new byte[0]));
        assertThat(inFlight.join().status()).isEqualTo(200);
        assertThat(old.grayCohort()).isEqualTo(GrayCohort.CANDIDATE);
        assertThat(old.grayFallback()).isTrue();
        assertThat(fixture.targets).extracting(t -> t.instance().instanceId()).containsExactly("a", "c", "b", "c");
        assertThat(fixture.budgets).containsExactly(Duration.ofSeconds(6), Duration.ofSeconds(6),
                Duration.ofMillis(5250), Duration.ofMillis(5250));
        assertThat(fixture.grayOutcomes).containsExactly("fallback:candidate_exhausted");
    }

    @Test
    void retriesStayOnBaselineAfterCandidateReturns() {
        Fixture fixture = new Fixture(GrayFallback.BASELINE, 2);
        var first = instance("a", 8081, "v1");
        var second = instance("b", 8082, "v1");
        fixture.directory.replace("demo-provider", List.of(first, second));
        var pending = new CompletableFuture<GatewayResponse>();
        fixture.enqueue(pending, CompletableFuture.completedFuture(new GatewayResponse(200, Map.of(), new byte[0])));
        RequestContext request = fixture.context();
        request.grayCohort(GrayCohort.CANDIDATE);
        var result = fixture.execute(request);
        fixture.directory.replace("demo-provider", List.of(first, second, instance("c", 8083, "v2")));
        pending.complete(new GatewayResponse(502, Map.of(), new byte[0]));
        assertThat(result.join().status()).isEqualTo(200);
        assertThat(fixture.attemptCohorts).containsExactly("baseline", "baseline");
        assertThat(fixture.grayOutcomes).containsExactly("fallback:candidate_unavailable");
    }

    private static void assertCode(CompletableFuture<?> future, GatewayErrorCode code) {
        Throwable failure = catchThrowable(future::join);
        assertThat(GatewayErrors.unwrap(failure)).isInstanceOfSatisfying(GatewayException.class,
                exception -> assertThat(exception.code()).isEqualTo(code));
    }

    private static CompletableFuture<GatewayResponse> failure() {
        return CompletableFuture.failedFuture(new UpstreamCallException(
                GatewayErrorCode.GATEWAY_TIMEOUT, true, true, AttemptFailureKind.RESPONSE_TIMEOUT));
    }

    private static UpstreamInstance instance(String id, int port, String version) {
        return new UpstreamInstance("demo-provider", id, "127.0.0.1", port, 1, true, true, "http",
                ServiceVersionStatus.VALID, version);
    }

    private static final class Fixture {
        final ServiceDirectory directory = new ServiceDirectory(
                new InstanceHealthSettings(1, Duration.ofSeconds(1), Duration.ofSeconds(5)), CLOCK);
        final CircuitBreakerRegistry circuits = new CircuitBreakerRegistry();
        final Deque<CompletableFuture<GatewayResponse>> responses = new ArrayDeque<>();
        final List<ResolvedTarget> targets = new ArrayList<>();
        final List<String> attemptCohorts = new ArrayList<>();
        final List<String> grayOutcomes = new ArrayList<>();
        final List<Duration> budgets = new ArrayList<>();
        long elapsedNanos;
        boolean rejectBeforeStart;
        final GatewayConfigStore store;
        final ResilientUpstreamExecutor executor;

        Fixture(GrayFallback fallback, int maxAttempts) {
            store = new GatewayConfigStore(config(fallback, maxAttempts, 10000),
                    CLOCK, new GatewayConfigCapabilities(true, false), null);
            store.onReconcile(circuits::reconcile);
            GatewayMetrics metrics = new GatewayMetrics() {
                @Override
                public void upstreamAttempt(String routeId, String cohort, String result,
                        boolean initial, boolean http5xx, long durationNanos) {
                    attemptCohorts.add(cohort);
                }

                @Override
                public void grayOutcome(String routeId, String outcome, String reason) {
                    grayOutcomes.add(outcome + ":" + reason);
                }
            };
            UpstreamInvoker invoker = context -> (target, timing, started) -> {
                if (rejectBeforeStart) {
                    return CompletableFuture.failedFuture(new UpstreamCallException(
                            GatewayErrorCode.SERVICE_UNAVAILABLE, false, false, AttemptFailureKind.INTERNAL));
                }
                assertThat(started.getAsBoolean()).isTrue();
                targets.add(target);
                budgets.add(timing.remainingBudget());
                return responses.removeFirst();
            };
            executor = new ResilientUpstreamExecutor(invoker, new UpstreamTargetResolver(directory), directory,
                    circuits, new ImmediateDelays(), Duration.ofSeconds(2), CLOCK, () -> elapsedNanos,
                    new BackoffCalculator(() -> 0), metrics);
        }

        static GatewayConfigCandidate config(GrayFallback fallback, int maxAttempts, int points) {
            Route route = new Route("demo", "/**", Set.of("GET"),
                    new UpstreamTarget.Service("demo-provider", ""), 0, AuthPolicy.NONE, null,
                    new ResiliencePolicy(Duration.ofSeconds(2),
                            new RetryPolicy(maxAttempts, Duration.ZERO, Duration.ZERO),
                            new CircuitBreakerPolicy(5, 1, 50, Duration.ofSeconds(1), 1)),
                    new GrayPolicy("v1", "v2", points, GrayKey.HEADER, "X-User-Id", fallback));
            return new GatewayConfigCandidate(List.of(route), List.of());
        }

        @SafeVarargs
        final void enqueue(CompletableFuture<GatewayResponse>... futures) {
            responses.addAll(List.of(futures));
        }

        RequestContext context() {
            RequestContext context = new RequestContext(new GatewayRequest("GET", URI.create("/echo"),
                    Map.of("X-User-Id", List.of("sample")), new byte[0], "127.0.0.1", "trace"), store.current());
            context.routeMatch(context.snapshot().routes().match("GET", "/echo"));
            return context;
        }

        CompletableFuture<GatewayResponse> execute(RequestContext context) {
            return executor.execute(context);
        }
    }

    private static final class ImmediateDelays implements DelayScheduler {
        @Override
        public CompletableFuture<Void> schedule(Duration delay) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public void close() {
        }
    }
}
