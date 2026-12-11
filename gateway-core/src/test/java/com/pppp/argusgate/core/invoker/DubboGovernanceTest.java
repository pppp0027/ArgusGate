package com.pppp.argusgate.core.invoker;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import com.pppp.argusgate.core.config.GatewayConfigCapabilities;
import com.pppp.argusgate.core.config.GatewayConfigStore;
import com.pppp.argusgate.core.error.GatewayErrorCode;
import com.pppp.argusgate.core.error.GatewayErrors;
import com.pppp.argusgate.core.error.GatewayException;
import com.pppp.argusgate.core.observability.GatewayMetrics;
import com.pppp.argusgate.core.registry.InstanceHealthSettings;
import com.pppp.argusgate.core.registry.ServiceDirectory;
import com.pppp.argusgate.core.registry.UpstreamInstance;
import com.pppp.argusgate.core.request.GatewayRequest;
import com.pppp.argusgate.core.request.GatewayResponse;
import com.pppp.argusgate.core.request.RequestContext;
import com.pppp.argusgate.core.resilience.*;
import com.pppp.argusgate.model.config.GatewayConfigCandidate;
import com.pppp.argusgate.model.route.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.*;

class DubboGovernanceTest {
    private static final Clock CLOCK = Clock.systemUTC();
    private static final CircuitBreakerPolicy CIRCUIT = new CircuitBreakerPolicy(5, 1, 50, Duration.ofSeconds(1), 1);

    @Test
    void parameterFailurePrecedesCircuitAdmissionAndSelection() {
        Fixture f = new Fixture(true);
        var permit = (CircuitDecision.Allowed) f.circuits.admit(f.store.current(), "rpc", CLOCK.instant());
        f.circuits.record("rpc", permit, CircuitResult.FAILURE, CLOCK.instant());
        assertThat(f.circuits.state("rpc")).contains(CircuitState.OPEN);
        UpstreamInvoker invalid = context -> { throw new GatewayException(GatewayErrorCode.BAD_REQUEST); };
        RequestContext context = f.context();
        assertCode(f.executor(invalid).execute(context), GatewayErrorCode.BAD_REQUEST);
        assertThat(context.upstreamAttempts()).isZero();
        assertThat(context.upstreamInstance()).isEqualTo("-");
        assertThat(context.circuitOutcome()).isEqualTo(CircuitOutcome.NOT_APPLICABLE);
        assertThat(f.attemptMetrics).isEmpty();
    }

    @Test
    void rejectionDoesNotCountAttemptRetryOrDownstreamFailure() {
        Fixture f = new Fixture(true);
        UpstreamInvoker rejected = context -> (target, timing, started) -> CompletableFuture.failedFuture(
                new UpstreamCallException(GatewayErrorCode.SERVICE_UNAVAILABLE, false, false, AttemptFailureKind.INTERNAL));
        RequestContext context = f.context();
        assertCode(f.executor(rejected).execute(context), GatewayErrorCode.SERVICE_UNAVAILABLE);
        assertThat(context.upstreamAttempts()).isZero();
        assertThat(context.upstreamInstance()).isEqualTo("-");
        assertThat(f.attemptMetrics).isEmpty();
        assertThat(f.retryMetrics).isEmpty();
        assertThat(f.circuits.state("rpc")).contains(CircuitState.CLOSED);
        assertThat(f.directory.instanceCount("svc", ServiceDirectory.InstanceState.EJECTED)).isZero();
    }

    @Test
    void cancellingQueuedTaskPreventsLateDispatchAndReleasesAdmission() {
        Fixture f = new Fixture(true);
        AtomicReference<BooleanSupplier> dispatch = new AtomicReference<>();
        CompletableFuture<GatewayResponse> queued = new CompletableFuture<>();
        UpstreamInvoker waiting = context -> (target, timing, started) -> { dispatch.set(started); return queued; };
        RequestContext context = f.context();
        var result = f.executor(waiting).execute(context);
        assertThat(result.cancel(true)).isTrue();
        assertThat(result.cancel(true)).isFalse();
        assertThat(dispatch.get().getAsBoolean()).isFalse();
        assertThat(queued).isCancelled();
        assertThat(context.upstreamAttempts()).isZero();
        assertThat(f.attemptMetrics).isEmpty();
        assertThat(f.directory.instanceCount("svc", ServiceDirectory.InstanceState.EJECTED)).isZero();
    }

    @Test
    void businessFailureCountsDownstreamFailureWithoutRetry() {
        Fixture f = new Fixture(true);
        UpstreamInvoker businessFailure = context -> (target, timing, started) -> {
            assertThat(started.getAsBoolean()).isTrue();
            return CompletableFuture.failedFuture(new UpstreamCallException(GatewayErrorCode.BAD_GATEWAY,
                    true, false, AttemptFailureKind.INTERNAL));
        };
        RequestContext context = f.context();
        assertCode(f.executor(businessFailure).execute(context), GatewayErrorCode.BAD_GATEWAY);
        assertThat(context.upstreamAttempts()).isEqualTo(1);
        assertThat(context.upstreamInstance()).isEqualTo("a");
        assertThat(context.circuitOutcome()).isEqualTo(CircuitOutcome.FAILURE);
        assertThat(f.circuits.state("rpc")).contains(CircuitState.OPEN);
        assertThat(f.directory.instanceCount("svc", ServiceDirectory.InstanceState.EJECTED)).isEqualTo(1);
        assertThat(f.attemptMetrics).containsExactly("failure");
        assertThat(f.retryMetrics).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void retryRequiresExplicitIdempotencyAndUsesAnotherInstance(boolean idempotent) {
        Fixture f = new Fixture(idempotent);
        List<String> selected = new ArrayList<>();
        List<AttemptTiming> timings = new ArrayList<>();
        UpstreamInvoker transport = context -> new UpstreamInvoker.PreparedCall() {
            @Override public boolean retryAllowed() { return idempotent; }
            @Override public CompletableFuture<GatewayResponse> invoke(ResolvedTarget target, AttemptTiming timing,
                                                                        BooleanSupplier started) {
                assertThat(started.getAsBoolean()).isTrue();
                timings.add(timing);
                selected.add(target.instance().instanceId());
                return selected.size() == 1
                        ? CompletableFuture.failedFuture(new UpstreamCallException(GatewayErrorCode.GATEWAY_TIMEOUT,
                                true, true, AttemptFailureKind.RESPONSE_TIMEOUT))
                        : CompletableFuture.completedFuture(new GatewayResponse(200, Map.of(), new byte[0]));
            }
        };
        RequestContext context = f.context();
        var result = f.executor(transport).execute(context);
        if (idempotent) {
            assertThat(result.join().status()).isEqualTo(200);
            assertThat(selected).containsExactly("a", "b");
            assertThat(f.retryMetrics).containsExactly("response_timeout");
            assertThat(context.circuitOutcome()).isEqualTo(CircuitOutcome.SUCCESS);
        } else {
            assertCode(result, GatewayErrorCode.GATEWAY_TIMEOUT);
            assertThat(selected).containsExactly("a");
            assertThat(f.retryMetrics).isEmpty();
        }
        assertThat(context.upstreamAttempts()).isEqualTo(idempotent ? 2 : 1);
        // The route-fixed attempt timeout is identical across retries; the total budget shrinks.
        assertThat(timings).extracting(AttemptTiming::attemptTimeout).containsOnly(Duration.ofSeconds(1));
        assertThat(timings).allSatisfy(timing -> assertThat(timing.remainingBudget()).isPositive());
        if (timings.size() == 2) {
            assertThat(timings.get(1).remainingBudget()).isLessThan(timings.get(0).remainingBudget());
        }
    }

    @Test
    void protocolMismatchIsUnavailableWithoutTakingProbeOrRecordingAttempt() {
        Fixture f = new Fixture(true);
        f.directory.replace("svc", List.of(new UpstreamInstance("svc", "http-only", "127.0.0.1", 12345,
                1, true, true, "http")));
        UpstreamInvoker never = context -> (target, timing, started) -> { throw new AssertionError("wrong protocol selected"); };
        RequestContext context = f.context();
        assertCode(f.executor(never).execute(context), GatewayErrorCode.SERVICE_UNAVAILABLE);
        assertThat(context.upstreamAttempts()).isZero();
        assertThat(f.circuits.state("rpc")).contains(CircuitState.CLOSED);
    }

    private static void assertCode(CompletableFuture<?> future, GatewayErrorCode code) {
        assertThat(GatewayErrors.unwrap(catchThrowable(future::join))).isInstanceOfSatisfying(GatewayException.class,
                failure -> assertThat(failure.code()).isEqualTo(code));
    }

    private static final class Fixture {
        final ServiceDirectory directory = new ServiceDirectory(new InstanceHealthSettings(1,
                Duration.ofSeconds(1), Duration.ofSeconds(5)), CLOCK);
        final CircuitBreakerRegistry circuits = new CircuitBreakerRegistry();
        final GatewayConfigStore store;
        final List<String> attemptMetrics = new ArrayList<>();
        final List<String> retryMetrics = new ArrayList<>();
        Fixture(boolean idempotent) {
            Route route = new Route("rpc", "/rpc", Set.of("GET"), new UpstreamTarget.Dubbo("svc",
                    "example.EchoService", "echo", List.of("java.lang.String"), "", "", idempotent),
                    0, AuthPolicy.NONE, null, new ResiliencePolicy(Duration.ofSeconds(1),
                    new RetryPolicy(2, Duration.ZERO, Duration.ZERO), CIRCUIT));
            store = new GatewayConfigStore(new GatewayConfigCandidate(List.of(route), List.of()), CLOCK,
                    new GatewayConfigCapabilities(true, false, true), null);
            store.onReconcile(circuits::reconcile);
            directory.replace("svc", List.of(new UpstreamInstance("svc", "a", "127.0.0.1", 12345, 1, true, true, "dubbo"),
                    new UpstreamInstance("svc", "b", "127.0.0.1", 12346, 1, true, true, "dubbo")));
        }
        RequestContext context() {
            RequestContext context = new RequestContext(new GatewayRequest("GET", URI.create("/rpc"),
                    Map.of(), new byte[0], "127.0.0.1", "test"), store.current());
            context.routeMatch(store.current().routes().match("GET", "/rpc"));
            return context;
        }
        ResilientUpstreamExecutor executor(UpstreamInvoker invoker) {
            DelayScheduler delays = new DelayScheduler() {
                public CompletableFuture<Void> schedule(Duration delay) { return CompletableFuture.completedFuture(null); }
                public void close() { }
            };
            GatewayMetrics metrics = new GatewayMetrics() {
                public void upstreamAttempt(String route, String result, long nanos) { attemptMetrics.add(result); }
                public void retry(String route, String reason) { retryMetrics.add(reason); }
            };
            return new ResilientUpstreamExecutor(invoker, new UpstreamTargetResolver(directory), directory,
                    circuits, delays, Duration.ofSeconds(1), CLOCK, System::nanoTime,
                    new BackoffCalculator(() -> 0), metrics);
        }
    }
}
