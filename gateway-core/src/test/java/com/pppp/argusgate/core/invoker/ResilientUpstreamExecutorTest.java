package com.pppp.argusgate.core.invoker;

import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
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
import java.util.concurrent.atomic.AtomicLong;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pppp.argusgate.model.config.GatewayConfigCapabilities;
import com.pppp.argusgate.core.config.GatewayConfigStore;
import com.pppp.argusgate.core.error.GatewayErrorCode;
import com.pppp.argusgate.core.error.GatewayErrors;
import com.pppp.argusgate.core.error.GatewayException;
import com.pppp.argusgate.core.registry.InstanceHealthSettings;
import com.pppp.argusgate.core.registry.ServiceDirectory;
import com.pppp.argusgate.core.registry.UpstreamInstance;
import com.pppp.argusgate.core.request.GatewayRequest;
import com.pppp.argusgate.core.request.GatewayResponse;
import com.pppp.argusgate.core.request.RequestContext;
import com.pppp.argusgate.core.observability.GatewayMetrics;
import com.pppp.argusgate.core.resilience.BackoffCalculator;
import com.pppp.argusgate.core.resilience.CircuitBreakerRegistry;
import com.pppp.argusgate.core.resilience.CircuitOutcome;
import com.pppp.argusgate.core.resilience.CircuitState;
import com.pppp.argusgate.core.resilience.DelayScheduler;
import com.pppp.argusgate.model.config.GatewayConfigCandidate;
import com.pppp.argusgate.model.route.AuthPolicy;
import com.pppp.argusgate.model.route.CircuitBreakerPolicy;
import com.pppp.argusgate.model.route.ResiliencePolicy;
import com.pppp.argusgate.model.route.RetryPolicy;
import com.pppp.argusgate.model.route.Route;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ResilientUpstreamExecutorTest {

    private static final Duration TIMEOUT = Duration.ofMillis(100);
    private static final CircuitBreakerPolicy CIRCUIT = new CircuitBreakerPolicy(5, 1, 50,
            Duration.ofMillis(100), 2);
    private static final RetryPolicy RETRY = new RetryPolicy(3, Duration.ofMillis(20), Duration.ofMillis(40));

    @ParameterizedTest
    @ValueSource(strings = {"GET", "HEAD", "OPTIONS"})
    void safeMethodsRetryAndOnlyFinalResponseCounts(String method) {
        Fixture f = new Fixture("http://localhost:8082", new ResiliencePolicy(TIMEOUT, RETRY, CIRCUIT));
        f.responses.add(completed(503));
        f.responses.add(completed(502));
        f.responses.add(completed(200));
        RequestContext context = f.context(method);
        var result = f.executor.execute(context);
        assertThat(result).isNotDone();
        f.delays.next();
        assertThat(result).isNotDone();
        f.delays.next();
        assertThat(result.join().status()).isEqualTo(200);
        assertThat(context.upstreamAttempts()).isEqualTo(3);
        assertThat(context.circuitOutcome()).isEqualTo(CircuitOutcome.SUCCESS);
        assertThat(f.circuits.state("demo")).contains(CircuitState.CLOSED);
        assertThat(f.timeouts).containsExactly(TIMEOUT, TIMEOUT, TIMEOUT);
        assertThat(f.delays.waits).containsExactly(Duration.ofMillis(10), Duration.ofMillis(20));
    }

    @Test
    void httpAttemptTimeoutIsCappedByRemainingBudget() {
        Fixture f = new Fixture("http://localhost:8082", new ResiliencePolicy(Duration.ofSeconds(2),
                new RetryPolicy(2, Duration.ZERO, Duration.ZERO), null));
        f.answerNanos.set(Duration.ofSeconds(3).toNanos());
        f.responses.add(completed(503));
        f.responses.add(completed(200));
        RequestContext context = f.context("GET");
        var result = f.executor.execute(context);
        f.delays.next();
        assertThat(result.join().status()).isEqualTo(200);
        // Budget is two attempts of 2 s; the first consumed 3 s, so attempt two is capped at 1 s.
        assertThat(f.timeouts).containsExactly(Duration.ofSeconds(2), Duration.ofSeconds(1));
    }

    @ParameterizedTest
    @ValueSource(strings = {"POST", "PUT", "PATCH", "DELETE", "TRACE"})
    void unsafeMethodsNeverRetryEvenWithIdempotencyKey(String method) {
        Fixture f = new Fixture("http://localhost:8082", new ResiliencePolicy(TIMEOUT, RETRY, null));
        f.responses.add(completed(503));
        var context = f.context(method);
        assertThat(f.executor.execute(context).join().status()).isEqualTo(503);
        assertThat(context.upstreamAttempts()).isEqualTo(1);
        assertThat(f.delays.waits).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 404, 500})
    void respondingNonTransientErrorsDoNotRetry(int status) {
        Fixture f = new Fixture("http://localhost:8082", new ResiliencePolicy(TIMEOUT, RETRY, CIRCUIT));
        f.responses.add(completed(status));
        var context = f.context("GET");
        assertThat(f.executor.execute(context).join().status()).isEqualTo(status);
        assertThat(context.upstreamAttempts()).isEqualTo(1);
        assertThat(context.circuitOutcome()).isEqualTo(status < 500 ? CircuitOutcome.SUCCESS : CircuitOutcome.FAILURE);
        assertThat(f.delays.waits).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(ints = {502, 503, 504})
    void transientStatusesAreRetriedUpToConfiguredBound(int status) {
        Fixture f = new Fixture("http://localhost:8082", new ResiliencePolicy(TIMEOUT, RETRY, null));
        f.responses.add(completed(status));
        f.responses.add(completed(status));
        f.responses.add(completed(status));
        var context = f.context("GET");
        var result = f.executor.execute(context);
        f.delays.next();
        f.delays.next();
        assertThat(result.join().status()).isEqualTo(status);
        assertThat(context.upstreamAttempts()).isEqualTo(3);
    }

    @Test
    void transportFailuresRetryAndRetainFinalErrorMapping() {
        Fixture f = new Fixture("http://localhost:8082", new ResiliencePolicy(TIMEOUT, RETRY, CIRCUIT));
        f.responses.add(CompletableFuture.failedFuture(new ConnectException()));
        f.responses.add(CompletableFuture.failedFuture(new HttpConnectTimeoutException("test")));
        f.responses.add(CompletableFuture.failedFuture(new HttpTimeoutException("test")));
        var context = f.context("GET");
        var result = f.executor.execute(context);
        f.delays.next();
        f.delays.next();
        Throwable failure = catchThrowable(result::join);
        assertThat(f.errors.failure(context, failure, true).status()).isEqualTo(504);
        assertThat(context.upstreamAttempts()).isEqualTo(3);
        assertThat(f.circuits.state("demo")).contains(CircuitState.OPEN);
    }

    @Test
    void missingPolicyUsesGlobalTimeoutAndStillEjectsBadDiscoveryInstance() {
        Fixture f = new Fixture("lb://demo", null);
        f.directory.replace("demo", List.of(instance("a", 8082)));
        f.responses.add(CompletableFuture.failedFuture(new ConnectException()));
        var context = f.context("GET");
        var failure = catchThrowable(() -> f.executor.execute(context).join());
        assertThat(f.errors.failure(context, failure, true).status()).isEqualTo(502);
        assertThat(f.timeouts).containsExactly(Duration.ofSeconds(3));
        assertThat(f.executor.execute(f.context("GET"))).isCompletedExceptionally();
        assertThat(f.timeouts).hasSize(1);
        assertThat(context.circuitOutcome()).isEqualTo(CircuitOutcome.NOT_APPLICABLE);
    }

    @Test
    void retriesExcludeTriedInstancesAndReturnLastFailureWhenNoNewInstanceExists() {
        Fixture f = new Fixture("lb://demo", new ResiliencePolicy(TIMEOUT, RETRY, CIRCUIT));
        f.directory.replace("demo", List.of(instance("a", 8082), instance("b", 8083)));
        f.responses.add(completed(502));
        f.responses.add(completed(504));
        var context = f.context("GET");
        var result = f.executor.execute(context);
        f.delays.next();
        f.delays.next();
        assertThat(result.join().status()).isEqualTo(504);
        assertThat(f.targets).extracting(URI::getPort).containsExactly(8082, 8083);
        assertThat(context.upstreamInstance()).isEqualTo("b");
        assertThat(context.upstreamAttempts()).isEqualTo(2);
    }

    @Test
    void initialNoInstanceIsNotCircuitFailureAndOpenCircuitNeverSelectsOrCalls() {
        Fixture f = new Fixture("lb://demo", new ResiliencePolicy(TIMEOUT, RETRY, CIRCUIT));
        var missing = f.context("GET");
        assertCode(f.executor.execute(missing), GatewayErrorCode.SERVICE_UNAVAILABLE);
        assertThat(missing.upstreamAttempts()).isZero();
        assertThat(f.circuits.state("demo")).contains(CircuitState.CLOSED);
        f.directory.replace("demo", List.of(instance("a", 8082)));
        f.responses.add(completed(500));
        assertThat(f.executor.execute(f.context("POST")).join().status()).isEqualTo(500);
        var rejected = f.context("GET");
        Throwable failure = catchThrowable(() -> f.executor.execute(rejected).join());
        var gateway = (GatewayException) GatewayErrors.unwrap(failure);
        assertThat(gateway.code()).isEqualTo(GatewayErrorCode.CIRCUIT_OPEN);
        assertThat(gateway.headers()).containsEntry("Retry-After", "1");
        assertThat(rejected.circuitOutcome()).isEqualTo(CircuitOutcome.REJECTED);
        assertThat(rejected.upstreamAttempts()).isZero();
        assertThat(f.targets).hasSize(1);
    }

    @Test
    void oneLogicalRequestCanProbeOnlyOneExpiredInstance() {
        Fixture f = new Fixture("lb://demo", new ResiliencePolicy(TIMEOUT, RETRY, null));
        f.directory.replace("demo", List.of(instance("a", 8082), instance("b", 8083), instance("c", 8084)));
        for (String id : List.of("a", "b")) {
            var selection = f.directory.selectForAttempt("demo", Set.of("a".equals(id) ? "b" : "a", "c"), f.clock.instant()).orElseThrow();
            f.directory.recordAttempt(selection, com.pppp.argusgate.core.resilience.AttemptOutcome.FAILURE);
        }
        f.nanos.set(Duration.ofSeconds(1).toNanos());
        f.responses.add(completed(503));
        f.responses.add(completed(200));
        var context = f.context("GET");
        var result = f.executor.execute(context);
        f.delays.next();
        assertThat(result.join().status()).isEqualTo(200);
        assertThat(f.targets).extracting(URI::getPort).containsExactly(8082, 8084);
    }

    @Test
    void cancellationStopsExchangeAndBackoffWithoutCircuitFailure() {
        Fixture f = new Fixture("http://localhost:8082", new ResiliencePolicy(TIMEOUT, RETRY, CIRCUIT));
        CompletableFuture<GatewayResponse> exchange = new CompletableFuture<>();
        f.responses.add(exchange);
        var context = f.context("GET");
        var result = f.executor.execute(context);
        assertThat(result.cancel(true)).isTrue();
        assertThat(result.cancel(true)).isFalse();
        assertThat(result).isCancelled();
        assertThat(exchange).isCancelled();
        assertThat(context.circuitOutcome()).isEqualTo(CircuitOutcome.CANCELLED);
        assertThat(f.circuits.state("demo")).contains(CircuitState.CLOSED);
        assertThat(f.delays.waits).isEmpty();

        f.responses.add(completed(503));
        var waiting = f.context("GET");
        var pending = f.executor.execute(waiting);
        assertThat(pending.cancel(true)).isTrue();
        assertThat(pending.cancel(true)).isFalse();
        assertThat(pending).isCancelled();
        assertThat(f.delays.queue.getFirst()).isCancelled();
        f.delays.next();
        assertThat(waiting.upstreamAttempts()).isEqualTo(1);
        assertThat(waiting.circuitOutcome()).isEqualTo(CircuitOutcome.CANCELLED);
    }

    @Test
    void cancellationReleasesInstanceProbeAndHalfOpenPermit() {
        Fixture f = new Fixture("lb://demo", new ResiliencePolicy(TIMEOUT, null, CIRCUIT));
        f.directory.replace("demo", List.of(instance("a", 8082)));
        f.responses.add(completed(500));
        f.executor.execute(f.context("GET")).join();
        f.nanos.set(Duration.ofSeconds(1).toNanos());
        f.responses.add(new CompletableFuture<>());
        var context = f.context("GET");
        var result = f.executor.execute(context);
        assertThat(result.cancel(true)).isTrue();
        assertThat(result.cancel(true)).isFalse();
        assertThat(result).isCancelled();
        assertThat(context.circuitOutcome()).isEqualTo(CircuitOutcome.CANCELLED);
        assertThat(f.directory.selectForAttempt("demo", Set.of(), f.clock.instant())).isPresent();
        assertThat(f.circuits.admit("demo", f.clock.instant())).isInstanceOf(com.pppp.argusgate.core.resilience.CircuitDecision.Allowed.class);
    }

    @Test
    void completedResponseCannotBeCancelledOrRewritten() {
        Fixture f = new Fixture("http://localhost:8082", new ResiliencePolicy(TIMEOUT, null, CIRCUIT));
        f.responses.add(completed(200));
        var result = f.executor.execute(f.context("GET"));
        GatewayResponse response = result.join();
        assertThat(result.cancel(true)).isFalse();
        assertThat(result.cancel(true)).isFalse();
        assertThat(result).isCompletedWithValue(response);
    }

    @Test
    void completedFailureCannotBeCancelledOrRewritten() {
        Fixture f = new Fixture("http://localhost:8082", new ResiliencePolicy(TIMEOUT, null, CIRCUIT));
        ConnectException failure = new ConnectException("test");
        f.responses.add(CompletableFuture.failedFuture(failure));
        var result = f.executor.execute(f.context("GET"));
        assertThat(catchThrowable(result::join)).isNotNull();
        assertThat(result.cancel(true)).isFalse();
        assertThat(catchThrowable(result::join)).hasCause(failure);
    }

    @Test
    void totalBudgetIncludesBaseBackoffsAndShrinksNextAttemptTimeout() {
        Fixture f = new Fixture("http://localhost:8082", new ResiliencePolicy(TIMEOUT, RETRY, null));
        CompletableFuture<GatewayResponse> exchange = new CompletableFuture<>();
        f.responses.add(exchange);
        f.responses.add(completed(200));
        var result = f.executor.execute(f.context("GET"));
        // Budget = 3*100 +20+40 =360ms, measured from terminal entry.
        f.nanos.set(Duration.ofMillis(330).toNanos());
        exchange.complete(new GatewayResponse(503, Map.of(), new byte[0]));
        f.delays.next(); // equal jitter 10ms => 20ms left
        assertThat(result.join().status()).isEqualTo(200);
        assertThat(f.timeouts).containsExactly(TIMEOUT, Duration.ofMillis(20));
    }

    @Test
    void insufficientBudgetOrDelayedSchedulerReturnsLastFailureWithoutAnotherCall() {
        Fixture f = new Fixture("http://localhost:8082", new ResiliencePolicy(TIMEOUT, RETRY, null));
        CompletableFuture<GatewayResponse> exchange = new CompletableFuture<>();
        f.responses.add(exchange);
        var result = f.executor.execute(f.context("GET"));
        f.nanos.set(Duration.ofMillis(355).toNanos());
        exchange.complete(new GatewayResponse(502, Map.of(), new byte[0]));
        assertThat(result.join().status()).isEqualTo(502);
        assertThat(f.delays.waits).isEmpty();

        Fixture late = new Fixture("http://localhost:8082", new ResiliencePolicy(TIMEOUT, RETRY, null));
        late.responses.add(completed(503));
        var pending = late.executor.execute(late.context("GET"));
        late.nanos.set(Duration.ofSeconds(1).toNanos());
        late.delays.next();
        assertThat(pending.join().status()).isEqualTo(503);
        assertThat(late.targets).hasSize(1);
    }

    @Test
    void closedSchedulerReturnsLastResponseAndDoesNotCreateANewAttempt() {
        Fixture f = new Fixture("http://localhost:8082", new ResiliencePolicy(TIMEOUT, RETRY, CIRCUIT));
        f.delays.closed = true;
        f.responses.add(completed(503));
        assertThat(f.executor.execute(f.context("GET")).join().status()).isEqualTo(503);
        assertThat(f.targets).hasSize(1);
    }

    @Test
    void internalFailuresNeverRetryOrCountAsDownstreamFailures() {
        Fixture f = new Fixture("lb://demo", new ResiliencePolicy(TIMEOUT, RETRY, CIRCUIT));
        f.directory.replace("demo", List.of(instance("a", 8082)));
        f.responses.add(CompletableFuture.failedFuture(new IllegalArgumentException("test-only-secret")));
        var context = f.context("GET");
        assertCode(f.executor.execute(context), GatewayErrorCode.INTERNAL_ERROR);
        assertThat(f.delays.waits).isEmpty();
        assertThat(f.circuits.state("demo")).contains(CircuitState.CLOSED);
        assertThat(f.directory.select("demo")).isPresent();
    }

    @Test
    void inFlightRetryKeepsOldTimeoutAndTargetWhileNewRequestUsesUpdatedPolicy() {
        Fixture f = new Fixture("http://localhost:8082", new ResiliencePolicy(TIMEOUT, RETRY, null));
        CompletableFuture<GatewayResponse> first = new CompletableFuture<>();
        f.responses.add(first);
        var old = f.context("GET");
        var running = f.executor.execute(old);
        Route updated = route("http://localhost:8083", new ResiliencePolicy(Duration.ofMillis(200), null, null));
        f.store.update(new GatewayConfigCandidate(List.of(updated), List.of()));
        f.responses.add(completed(200));
        f.responses.add(completed(200));
        first.complete(new GatewayResponse(503, Map.of(), new byte[0]));
        f.delays.next();
        assertThat(running.join().status()).isEqualTo(200);
        assertThat(f.executor.execute(f.context("GET")).join().status()).isEqualTo(200);
        assertThat(f.targets).extracting(URI::getPort).containsExactly(8082, 8082, 8083);
        assertThat(f.timeouts).containsExactly(TIMEOUT, TIMEOUT, Duration.ofMillis(200));
    }

    @Test
    void concurrentCancellationHasExactlyOneWinner() throws Exception {
        var workers = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < 50; i++) {
                Fixture f = new Fixture("http://localhost:8082", new ResiliencePolicy(TIMEOUT, null, CIRCUIT));
                CompletableFuture<GatewayResponse> exchange = new CompletableFuture<>();
                f.responses.add(exchange);
                var context = f.context("GET");
                var result = f.executor.execute(context);
                var barrier = new java.util.concurrent.CyclicBarrier(2);
                var first = workers.submit(() -> { barrier.await(); return result.cancel(true); });
                var second = workers.submit(() -> { barrier.await(); return result.cancel(true); });
                boolean firstResult = first.get(2, java.util.concurrent.TimeUnit.SECONDS);
                boolean secondResult = second.get(2, java.util.concurrent.TimeUnit.SECONDS);
                assertThat(firstResult ^ secondResult).isTrue();
                assertThat(result).isCancelled();
                assertThat(exchange).isCancelled();
                assertThat(context.circuitOutcome()).isEqualTo(CircuitOutcome.CANCELLED);
                assertThat(f.circuits.state("demo")).contains(CircuitState.CLOSED);
            }
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    void racingCancellationAgainstRetryDispatchNeverLeavesAnExchangeRunning() throws Exception {
        var workers = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < 50; i++) {
                Fixture f = new Fixture("http://localhost:8082", new ResiliencePolicy(TIMEOUT, RETRY, CIRCUIT));
                CompletableFuture<GatewayResponse> second = new CompletableFuture<>();
                f.responses.add(completed(503));
                f.responses.add(second);
                var context = f.context("GET");
                var result = f.executor.execute(context);
                var barrier = new java.util.concurrent.CyclicBarrier(2);
                var dispatch = workers.submit(() -> { barrier.await(); f.delays.next(); return null; });
                var cancel = workers.submit(() -> { barrier.await(); return result.cancel(true); });
                dispatch.get(2, java.util.concurrent.TimeUnit.SECONDS);
                assertThat(cancel.get(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                assertThat(result).isCancelled();
                assertThat(context.upstreamAttempts()).isBetween(1, 2);
                if (context.upstreamAttempts() == 2) {
                    assertThat(second).isCancelled();
                }
                assertThat(context.circuitOutcome()).isEqualTo(CircuitOutcome.CANCELLED);
                assertThat(f.circuits.state("demo")).contains(CircuitState.CLOSED);
            }
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    void completionAndCancellationRaceSettleExactlyOneLogicalOutcome() throws Exception {
        var workers = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < 50; i++) {
                Fixture f = new Fixture("http://localhost:8082", new ResiliencePolicy(TIMEOUT, null, CIRCUIT));
                CompletableFuture<GatewayResponse> exchange = new CompletableFuture<>();
                f.responses.add(exchange);
                var context = f.context("GET");
                var result = f.executor.execute(context);
                var barrier = new java.util.concurrent.CyclicBarrier(2);
                var complete = workers.submit(() -> {
                    barrier.await();
                    exchange.complete(new GatewayResponse(500, Map.of(), new byte[0]));
                    return null;
                });
                var cancel = workers.submit(() -> { barrier.await(); return result.cancel(true); });
                complete.get(2, java.util.concurrent.TimeUnit.SECONDS);
                boolean cancelResult = cancel.get(2, java.util.concurrent.TimeUnit.SECONDS);
                if (result.isCancelled()) {
                    assertThat(cancelResult).isTrue();
                    assertThat(context.circuitOutcome()).isEqualTo(CircuitOutcome.CANCELLED);
                    assertThat(f.circuits.state("demo")).contains(CircuitState.CLOSED);
                } else {
                    assertThat(cancelResult).isFalse();
                    assertThat(result.join().status()).isEqualTo(500);
                    assertThat(context.circuitOutcome()).isEqualTo(CircuitOutcome.FAILURE);
                    assertThat(f.circuits.state("demo")).contains(CircuitState.OPEN);
                }
            }
        } finally {
            workers.shutdownNow();
        }
    }

    private static void assertCode(CompletableFuture<?> result, GatewayErrorCode code) {
        Throwable failure = catchThrowable(result::join);
        assertThat(GatewayErrors.unwrap(failure)).isInstanceOfSatisfying(GatewayException.class,
                exception -> assertThat(exception.code()).isEqualTo(code));
    }

    private static CompletableFuture<GatewayResponse> completed(int status) {
        return CompletableFuture.completedFuture(new GatewayResponse(status, Map.of(), new byte[0]));
    }

    private static UpstreamInstance instance(String id, int port) {
        return new UpstreamInstance("demo", id, "127.0.0.1", port, 1, true, true, "http");
    }

    private static Route route(String target, ResiliencePolicy policy) {
        return new Route("demo", "/**", Set.of("GET", "HEAD", "OPTIONS", "POST", "PUT", "PATCH", "DELETE", "TRACE"),
                URI.create(target), 0, AuthPolicy.NONE, null, policy);
    }

    private static final class Fixture {
        final AtomicLong nanos = new AtomicLong();
        final Clock clock = new Clock() {
            public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
            public Clock withZone(java.time.ZoneId zone) { return this; }
            public Instant instant() { return Instant.parse("2030-01-01T00:00:00Z").plusNanos(nanos.get()); }
        };
        final ServiceDirectory directory = new ServiceDirectory(new InstanceHealthSettings(1,
                Duration.ofMillis(100), Duration.ofSeconds(1)), clock);
        final CircuitBreakerRegistry circuits = new CircuitBreakerRegistry();
        final Deque<CompletableFuture<GatewayResponse>> responses = new ArrayDeque<>();
        final List<Duration> timeouts = new ArrayList<>();
        final List<URI> targets = new ArrayList<>();
        final AtomicLong answerNanos = new AtomicLong();
        final ManualDelays delays = new ManualDelays(nanos);
        final GatewayErrors errors = new GatewayErrors(new ObjectMapper());
        final GatewayConfigStore store;
        final ResilientUpstreamExecutor executor;

        Fixture(String target, ResiliencePolicy policy) {
            store = new GatewayConfigStore(new GatewayConfigCandidate(List.of(route(target, policy)), List.of()),
                    clock, new GatewayConfigCapabilities(true, false), null);
            store.onReconcile(circuits::reconcile);
            HttpUpstreamInvoker invoker = mock(HttpUpstreamInvoker.class);
            when(invoker.invoke(any(), any(), nullable(com.pppp.argusgate.model.auth.ApiKeyIdentity.class), any(), any()))
                    .thenAnswer(call -> {
                        nanos.addAndGet(answerNanos.get());
                        targets.add(call.getArgument(3));
                        timeouts.add(call.getArgument(4));
                        return responses.removeFirst();
                    });
            executor = new ResilientUpstreamExecutor(invoker, new UpstreamTargetResolver(directory), directory,
                    circuits, delays, Duration.ofSeconds(3), clock, nanos::get, new BackoffCalculator(() -> 0),
                    GatewayMetrics.NOOP);
        }

        RequestContext context(String method) {
            var context = new RequestContext(new GatewayRequest(method, URI.create("/echo?private-query"),
                    Map.of("Idempotency-Key", List.of("test-only")), new byte[0], "127.0.0.1", "trace"), store.current());
            context.routeMatch(context.snapshot().routes().match(method, "/echo"));
            return context;
        }
    }

    private static final class ManualDelays implements DelayScheduler {
        final AtomicLong nanos;
        final List<Duration> waits = new ArrayList<>();
        final Deque<CompletableFuture<Void>> queue = new ArrayDeque<>();
        int completed;
        boolean closed;
        ManualDelays(AtomicLong nanos) { this.nanos = nanos; }
        public CompletableFuture<Void> schedule(Duration delay) {
            if (closed) { return CompletableFuture.failedFuture(new IllegalStateException("closed")); }
            waits.add(delay);
            var future = new CompletableFuture<Void>();
            queue.add(future);
            return future;
        }
        void next() {
            nanos.addAndGet(waits.get(completed++).toNanos());
            queue.removeFirst().complete(null);
        }
        public void close() { closed = true; queue.forEach(future -> future.cancel(false)); }
    }
}
