package com.pppp.argusgate.core.invoker;

import java.time.Clock;
import java.time.Duration;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.function.LongSupplier;

import com.pppp.argusgate.core.error.GatewayErrorCode;
import com.pppp.argusgate.core.error.GatewayException;
import com.pppp.argusgate.core.gray.GrayReason;
import com.pppp.argusgate.core.registry.InstanceSelection;
import com.pppp.argusgate.core.registry.ServiceDirectory;
import com.pppp.argusgate.core.observability.GatewayMetrics;
import com.pppp.argusgate.core.request.GatewayResponse;
import com.pppp.argusgate.core.request.RequestContext;
import com.pppp.argusgate.core.resilience.AttemptFailureKind;
import com.pppp.argusgate.core.resilience.AttemptOutcome;
import com.pppp.argusgate.core.resilience.BackoffCalculator;
import com.pppp.argusgate.core.resilience.CircuitBreakerRegistry;
import com.pppp.argusgate.core.resilience.CircuitDecision;
import com.pppp.argusgate.core.resilience.CircuitOutcome;
import com.pppp.argusgate.core.resilience.CircuitResult;
import com.pppp.argusgate.core.resilience.DelayScheduler;
import com.pppp.argusgate.core.resilience.RetryDecision;
import com.pppp.argusgate.model.route.ResiliencePolicy;
import com.pppp.argusgate.model.route.RetryPolicy;
import com.pppp.argusgate.model.route.Route;
import com.pppp.argusgate.model.route.UpstreamTarget;

/** Terminal orchestration; HTTP transport, circuit rules and endpoint health remain separate. */
public final class ResilientUpstreamExecutor {

    private final UpstreamInvoker invoker;
    private final UpstreamTargetResolver resolver;
    private final ServiceDirectory directory;
    private final CircuitBreakerRegistry circuits;
    private final DelayScheduler delays;
    private final Duration defaultTimeout;
    private final Clock clock;
    private final LongSupplier nanoTime;
    private final BackoffCalculator backoff;
    private final GatewayMetrics metrics;

    public ResilientUpstreamExecutor(HttpUpstreamInvoker invoker, UpstreamTargetResolver resolver,
                                     ServiceDirectory directory, CircuitBreakerRegistry circuits,
                                     DelayScheduler delays, Duration defaultTimeout, Clock clock,
                                     LongSupplier nanoTime, BackoffCalculator backoff, GatewayMetrics metrics) {
        this(invoker == null ? null : UpstreamInvoker.http(invoker), resolver, directory, circuits, delays,
                defaultTimeout, clock, nanoTime, backoff, metrics);
    }

    public ResilientUpstreamExecutor(UpstreamInvoker invoker, UpstreamTargetResolver resolver,
                                     ServiceDirectory directory, CircuitBreakerRegistry circuits,
                                     DelayScheduler delays, Duration defaultTimeout, Clock clock,
                                     LongSupplier nanoTime, BackoffCalculator backoff, GatewayMetrics metrics) {
        if (invoker == null || resolver == null || circuits == null || delays == null || defaultTimeout == null
                || clock == null || nanoTime == null || backoff == null || metrics == null
                || defaultTimeout.isNegative() || defaultTimeout.isZero()) {
            throw new IllegalArgumentException("resilient executor dependencies must be present");
        }
        this.invoker = invoker;
        this.resolver = resolver;
        this.directory = directory;
        this.circuits = circuits;
        this.delays = delays;
        this.defaultTimeout = defaultTimeout;
        this.clock = clock;
        this.nanoTime = nanoTime;
        this.backoff = backoff;
        this.metrics = metrics;
    }

    public CompletableFuture<GatewayResponse> execute(RequestContext context) {
        if (context == null || context.routeMatch() == null) {
            return CompletableFuture.failedFuture(new GatewayException(GatewayErrorCode.INTERNAL_ERROR));
        }
        synchronized (context) {
            if (context.cancelled()) {
                return CompletableFuture.failedFuture(new CancellationException());
            }
        }
        try {
            UpstreamInvoker.PreparedCall call = invoker.prepare(context);
            if (call == null) { throw new IllegalStateException("upstream preparation returned no call"); }
            return start(context, call);
        } catch (GatewayException failure) {
            return CompletableFuture.failedFuture(failure);
        } catch (RuntimeException failure) {
            return CompletableFuture.failedFuture(new GatewayException(GatewayErrorCode.INTERNAL_ERROR));
        }
    }

    private CompletableFuture<GatewayResponse> start(RequestContext context, UpstreamInvoker.PreparedCall call) {
        long started = nanoTime.getAsLong();
        Route route = context.routeMatch().route();
        ResiliencePolicy policy = route.resiliencePolicy();
        Duration timeout = policy != null && policy.timeout() != null ? policy.timeout() : defaultTimeout;
        RetryPolicy retry = policy == null ? null : policy.retry();
        int maxAttempts = retry == null ? 1 : retry.maxAttempts();
        long budget = nanos(backoff.totalBudget(timeout, maxAttempts, retry));
        CircuitDecision decision = policy != null && policy.circuitBreaker() != null
                ? circuits.admit(context.snapshot(), route.routeId(), clock.instant()) : new CircuitDecision.Untracked();
        CircuitDecision.Allowed admission = decision instanceof CircuitDecision.Allowed allowed ? allowed : null;

        Run run;
        PostLockAction action;
        boolean releaseAdmission = false;
        synchronized (context) {
            if (route.target() instanceof UpstreamTarget.Service service) {
                context.upstreamService(service.serviceName());
            } else if (route.target() instanceof UpstreamTarget.Dubbo dubbo) {
                context.upstreamService(dubbo.serviceName());
            }
            if (context.cancelled()) {
                releaseAdmission = admission != null;
                if (releaseAdmission) {
                    context.circuitState(decision.state());
                    context.circuitOutcome(CircuitOutcome.CANCELLED);
                }
                run = null;
                action = null;
            } else {
                context.circuitState(decision.state());
                if (decision instanceof CircuitDecision.Rejected rejected) {
                    context.circuitOutcome(CircuitOutcome.REJECTED);
                    context.claimSettlement();
                    return CompletableFuture.failedFuture(new GatewayException(GatewayErrorCode.CIRCUIT_OPEN,
                            Map.of("Retry-After", Long.toString(Math.max(1, rejected.retryAfter().toSeconds())))));
                }
                run = new Run(context, route, timeout, retry, maxAttempts, budget, started, admission, call);
                action = run.attemptUnderLock();
            }
        }
        if (run == null) {
            if (releaseAdmission) {
                circuits.release(route.routeId(), admission);
            }
            return CompletableFuture.failedFuture(new CancellationException());
        }
        run.executeOutsideLock(action);
        return run.result;
    }

    private sealed interface PostLockAction {
        PostLockAction NONE = new None();

        record None() implements PostLockAction { }
        record ObserveExchange(CompletableFuture<GatewayResponse> exchange) implements PostLockAction { }
        record ObserveDelay(CompletableFuture<Void> delay) implements PostLockAction { }
        record Settle(GatewayResponse response, Throwable failure, CircuitResult outcome,
                      GrayReason grayFailureReason) implements PostLockAction { }
        record Cancel(boolean releaseCircuit, InstanceSelection selection,
                      CompletableFuture<?> operation, boolean mayInterruptIfRunning,
                      AttemptMetric attempt) implements PostLockAction { }
    }

    private record AttemptMetric(String routeId, String cohort, String result, long durationNanos,
                                 String retryReason, GrayReason fallbackReason, boolean initial, boolean http5xx) { }

    /**
     * Dispatch, health recording, and settlement/cancellation ownership share the request context
     * monitor so a cancel cannot slip between the last check and sendAsync or claim success while
     * completion owns settlement. Circuit recording/release, operation cancellation, future
     * listener registration, and result/access-log propagation all run outside this monitor.
     */
    private final class Run {
        private final RequestContext context;
        private final Route route;
        private final long timeoutNanos;
        private final RetryPolicy retry;
        private final int maxAttempts;
        private final long budgetNanos;
        private final long startedNanos;
        private final CircuitDecision.Allowed admission;
        private final UpstreamInvoker.PreparedCall call;
        private long dispatchSequence;
        private String attemptRetryReason;
        private GrayReason attemptFallbackReason;
        private final Set<String> tried = new HashSet<>();
        private final RunFuture result = new RunFuture();
        private CompletableFuture<?> activeOperation;
        private InstanceSelection activeSelection;
        private int attempts;
        private boolean usedProbe;
        private boolean finished;
        private boolean attemptOpen;
        private long attemptStartedNanos;
        private String pendingRetryReason;
        private GatewayResponse lastResponse;
        private Throwable lastFailure;
        private CircuitResult lastResult = CircuitResult.NOT_RECORDED;

        private final class RunFuture extends CompletableFuture<GatewayResponse> {
            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                PostLockAction action;
                synchronized (context) {
                    if (finished) {
                        return false;
                    }
                    action = claimCancelUnderLock(mayInterruptIfRunning);
                }
                executeOutsideLock(action);
                return true;
            }

            boolean finishCancel(boolean mayInterruptIfRunning) {
                return super.cancel(mayInterruptIfRunning);
            }
        }

        private Run(RequestContext context, Route route, Duration timeout, RetryPolicy retry,
                    int maxAttempts, long budget, long started, CircuitDecision.Allowed admission,
                    UpstreamInvoker.PreparedCall call) {
            this.context = context;
            this.route = route;
            this.timeoutNanos = nanos(timeout);
            this.retry = retry;
            this.maxAttempts = maxAttempts;
            this.budgetNanos = budget;
            this.startedNanos = started;
            this.admission = admission;
            this.call = call;
        }

        private PostLockAction attemptUnderLock() {
            if (finished) {
                return PostLockAction.NONE;
            }
            if (context.cancelled()) {
                return claimCancelUnderLock(true);
            }
            try {
                long remaining = remaining();
                if (remaining <= 0) {
                    return claimFinishLastUnderLock();
                }
                var resolution = resolver.resolveForAttempt(route, context, tried, clock.instant(), !usedProbe);
                if (resolution instanceof UpstreamResolution.GrayUnavailable unavailable) {
                    return claimFinishGrayUnavailableUnderLock(unavailable.reason());
                }
                if (resolution instanceof UpstreamResolution.NoInstance) {
                    if (attempts == 0) {
                        return claimFinishUnderLock(null, new GatewayException(GatewayErrorCode.SERVICE_UNAVAILABLE),
                                CircuitResult.NOT_RECORDED);
                    }
                    return claimFinishLastUnderLock();
                }
                if (!(resolution instanceof UpstreamResolution.Selected selected)) {
                    throw new IllegalStateException("unknown upstream resolution");
                }
                ResolvedTarget resolved = selected.target();
                activeSelection = resolved.selection();
                // Selection and URI construction also consume the total deadline.
                remaining = remaining();
                if (remaining <= 0) {
                    releaseSelectionUnderLock(AttemptOutcome.NOT_RECORDED);
                    return claimFinishLastUnderLock();
                }
                long sequence = ++dispatchSequence;
                CompletableFuture<GatewayResponse> exchange = call.invoke(resolved,
                        new AttemptTiming(Duration.ofNanos(timeoutNanos), Duration.ofNanos(remaining)),
                        () -> markStarted(sequence, selected));
                if (exchange == null) {
                    throw new IllegalStateException("upstream attempt returned no future");
                }
                activeOperation = exchange;
                return new PostLockAction.ObserveExchange(exchange);
            } catch (RuntimeException exception) {
                releaseSelectionUnderLock(AttemptOutcome.NOT_RECORDED);
                return claimFinishInternalUnderLock();
            }
        }

        private boolean markStarted(long sequence, UpstreamResolution.Selected selected) {
            synchronized (context) {
                if (finished || context.cancelled() || sequence != dispatchSequence || attemptOpen) {
                    return false;
                }
                ResolvedTarget target = selected.target();
                attemptFallbackReason = selected.fallbackReason();
                if (route.grayPolicy() != null) {
                    context.grayVersion(target.instance().serviceVersion());
                    if (attemptFallbackReason != null) {
                        context.grayFallback(true);
                    }
                }
                attemptStartedNanos = nanoTime.getAsLong();
                attemptOpen = true;
                attempts++;
                attemptRetryReason = pendingRetryReason;
                pendingRetryReason = null;
                context.upstreamAttempts(attempts);
                context.upstreamInstance(target.instance() == null ? null : target.instance().instanceId());
                if (target.instance() != null) {
                    tried.add(target.instance().instanceId());
                    usedProbe |= target.selection().probe();
                }
                return true;
            }
        }

        private void onAttemptComplete(GatewayResponse response, Throwable failure) {
            AttemptMetric attempt;
            PostLockAction action;
            synchronized (context) {
                attempt = finished ? null : takeAttemptMetric(attemptResult(response, failure),
                        response != null && response.status() >= 500 && response.status() < 600);
                action = completeUnderLock(response, failure);
            }
            if (response != null && response.stream() != null && !(action instanceof PostLockAction.Settle)) {
                response.stream().finish(com.pppp.argusgate.core.stream.StreamResult.CANCELLED);
            }
            recordAttempt(attempt);
            executeOutsideLock(action);
        }

        private PostLockAction completeUnderLock(GatewayResponse response, Throwable failure) {
            if (finished) {
                return PostLockAction.NONE;
            }
            if (context.cancelled()) {
                return claimCancelUnderLock(true);
            }
            activeOperation = null;
            try {
                boolean transientFailure;
                if (failure == null && response != null) {
                    releaseSelectionUnderLock(response.status() < 500 ? AttemptOutcome.SUCCESS : AttemptOutcome.FAILURE);
                    lastResult = response.status() < 500 ? CircuitResult.SUCCESS : CircuitResult.FAILURE;
                    lastResponse = response;
                    lastFailure = null;
                    transientFailure = RetryDecision.statusRetryable(response.status());
                } else {
                    Throwable cause = com.pppp.argusgate.core.error.GatewayErrors.unwrap(failure);
                    if (cause instanceof UpstreamCallException callFailure) {
                        releaseSelectionUnderLock(callFailure.downstreamFailure()
                                ? AttemptOutcome.FAILURE : AttemptOutcome.NOT_RECORDED);
                        lastResult = callFailure.downstreamFailure() ? CircuitResult.FAILURE : CircuitResult.NOT_RECORDED;
                        lastResponse = null;
                        lastFailure = callFailure;
                        transientFailure = callFailure.retryable();
                    } else {
                        AttemptFailureKind kind = UpstreamFailureClassifier.classify(failure);
                        if (!kind.upstreamFailure()) {
                            releaseSelectionUnderLock(AttemptOutcome.NOT_RECORDED);
                            return claimFinishInternalUnderLock();
                        }
                        releaseSelectionUnderLock(AttemptOutcome.FAILURE);
                        lastResult = CircuitResult.FAILURE;
                        lastResponse = null;
                        lastFailure = failure;
                        transientFailure = RetryDecision.failureRetryable(kind);
                    }
                }
                if (transientFailure && call.retryAllowed() && retry != null && attempts > 0 && attempts < maxAttempts
                        && RetryDecision.methodSafeToRetry(context.request().method())) {
                    return scheduleRetryUnderLock();
                }
                return claimFinishLastUnderLock();
            } catch (RuntimeException exception) {
                releaseSelectionUnderLock(AttemptOutcome.NOT_RECORDED);
                return claimFinishInternalUnderLock();
            }
        }

        private PostLockAction scheduleRetryUnderLock() {
            Duration wait = backoff.jitter(backoff.base(attempts, retry));
            if (remaining() <= nanos(wait)) {
                return claimFinishLastUnderLock();
            }
            CompletableFuture<Void> delay;
            try {
                delay = delays.schedule(wait);
            } catch (RuntimeException exception) {
                return claimFinishLastUnderLock();
            }
            pendingRetryReason = retryReason(lastResponse, lastFailure);
            activeOperation = delay;
            return new PostLockAction.ObserveDelay(delay);
        }

        private void onDelayComplete(Void ignored, Throwable failure) {
            PostLockAction action;
            synchronized (context) {
                if (finished) {
                    return;
                }
                activeOperation = null;
                if (context.cancelled()) {
                    action = claimCancelUnderLock(true);
                } else if (failure == null) {
                    action = attemptUnderLock();
                } else {
                    action = claimFinishLastUnderLock();
                }
            }
            executeOutsideLock(action);
        }

        private long remaining() {
            return budgetNanos - (nanoTime.getAsLong() - startedNanos);
        }

        private PostLockAction claimFinishLastUnderLock() {
            if (lastResponse == null && lastFailure == null) {
                return claimFinishUnderLock(null, new GatewayException(GatewayErrorCode.GATEWAY_TIMEOUT),
                        CircuitResult.NOT_RECORDED);
            }
            return claimFinishUnderLock(lastResponse, lastFailure, lastResult);
        }

        private PostLockAction claimFinishGrayUnavailableUnderLock(GrayReason reason) {
            return claimFinishUnderLock(null, new GatewayException(GatewayErrorCode.SERVICE_UNAVAILABLE),
                    CircuitResult.NOT_RECORDED, reason);
        }

        private PostLockAction claimFinishInternalUnderLock() {
            return claimFinishUnderLock(null, new GatewayException(GatewayErrorCode.INTERNAL_ERROR),
                    CircuitResult.NOT_RECORDED);
        }

        private PostLockAction claimFinishUnderLock(GatewayResponse response, Throwable failure, CircuitResult outcome) {
            return claimFinishUnderLock(response, failure, outcome, null);
        }

        private PostLockAction claimFinishUnderLock(GatewayResponse response, Throwable failure,
                                                    CircuitResult outcome, GrayReason grayFailureReason) {
            if (finished) {
                return PostLockAction.NONE;
            }
            finished = true;
            if (response == null || response.stream() == null) {
                context.claimSettlement();
            }
            if (admission != null) {
                context.circuitOutcome(switch (outcome) {
                    case SUCCESS -> CircuitOutcome.SUCCESS;
                    case FAILURE -> CircuitOutcome.FAILURE;
                    case NOT_RECORDED -> CircuitOutcome.NOT_APPLICABLE;
                });
            }
            return new PostLockAction.Settle(response, failure, outcome, grayFailureReason);
        }

        private PostLockAction claimCancelUnderLock(boolean mayInterruptIfRunning) {
            // Ownership is decided by this transition: the caller that flips finished under the
            // context monitor is the only one that may report a successful cancellation.
            finished = true;
            context.claimCancel();
            AttemptMetric attempt = takeAttemptMetric("cancelled", false);
            boolean releaseCircuit = admission != null;
            if (releaseCircuit) {
                context.circuitOutcome(CircuitOutcome.CANCELLED);
            }
            InstanceSelection selection = takeSelection();
            CompletableFuture<?> operation = activeOperation;
            activeOperation = null;
            return new PostLockAction.Cancel(releaseCircuit, selection, operation, mayInterruptIfRunning, attempt);
        }

        private void executeOutsideLock(PostLockAction action) {
            if (action instanceof PostLockAction.ObserveExchange observe) {
                observe.exchange().whenComplete(this::onAttemptComplete);
            } else if (action instanceof PostLockAction.ObserveDelay observe) {
                observe.delay().whenComplete(this::onDelayComplete);
            } else if (action instanceof PostLockAction.Settle settle) {
                if (settle.grayFailureReason() != null) {
                    recordGrayOutcome("failed", settle.grayFailureReason());
                }
                if (admission != null) {
                    circuits.record(route.routeId(), admission, settle.outcome(), clock.instant());
                }
                if (settle.failure() == null) {
                    result.complete(settle.response());
                } else {
                    result.completeExceptionally(settle.failure());
                }
            } else if (action instanceof PostLockAction.Cancel cancel) {
                recordAttempt(cancel.attempt());
                if (cancel.releaseCircuit()) {
                    circuits.release(route.routeId(), admission);
                }
                if (cancel.selection() != null && directory != null) {
                    directory.recordAttempt(cancel.selection(), AttemptOutcome.CANCELLED);
                }
                if (cancel.operation() != null) {
                    cancel.operation().cancel(cancel.mayInterruptIfRunning());
                }
                result.finishCancel(cancel.mayInterruptIfRunning());
            }
        }

        private AttemptMetric takeAttemptMetric(String result, boolean http5xx) {
            if (!attemptOpen) {
                return null;
            }
            attemptOpen = false;
            long duration = Math.max(0, nanoTime.getAsLong() - attemptStartedNanos);
            String retryReason = attemptRetryReason;
            attemptRetryReason = null;
            return new AttemptMetric(route.routeId(), context.grayAttemptCohort(), result,
                    duration, retryReason, attemptFallbackReason, attempts == 1, http5xx);
        }

        private String attemptResult(GatewayResponse response, Throwable failure) {
            if (failure != null && UpstreamFailureClassifier.classify(failure) == AttemptFailureKind.CANCELLED) {
                return "cancelled";
            }
            return response != null && response.status() < 500 ? "success" : "failure";
        }

        private String retryReason(GatewayResponse response, Throwable failure) {
            if (response != null) {
                return switch (response.status()) {
                    case 502 -> "status_502";
                    case 503 -> "status_503";
                    case 504 -> "status_504";
                    default -> null;
                };
            }
            return switch (UpstreamFailureClassifier.classify(failure)) {
                case CONNECT_FAILURE -> "connect_failure";
                case CONNECT_TIMEOUT -> "connect_timeout";
                case RESPONSE_TIMEOUT -> "response_timeout";
                default -> null;
            };
        }

        private void recordAttempt(AttemptMetric attempt) {
            if (attempt == null) {
                return;
            }
            if (attempt.fallbackReason() != null) { recordGrayOutcome("fallback", attempt.fallbackReason()); }
            if (attempt.retryReason() != null) { recordRetry(attempt.retryReason()); }
            try {
                metrics.upstreamAttempt(attempt.routeId(), attempt.cohort(), attempt.result(),
                        attempt.initial(), attempt.http5xx(), attempt.durationNanos());
            } catch (RuntimeException ignored) {
                // Telemetry must not change the response or cancellation semantics.
            }
        }

        private void recordRetry(String reason) {
            try {
                metrics.retry(route.routeId(), reason);
            } catch (RuntimeException ignored) {
                // Telemetry must not change the response or cancellation semantics.
            }
        }

        private void recordGrayOutcome(String outcome, GrayReason reason) {
            try {
                metrics.grayOutcome(route.routeId(), outcome, reason.logValue());
            } catch (RuntimeException ignored) {
                // Telemetry must not change the response or cancellation semantics.
            }
        }

        private InstanceSelection takeSelection() {
            InstanceSelection selection = activeSelection;
            activeSelection = null;
            return selection;
        }

        private void releaseSelectionUnderLock(AttemptOutcome outcome) {
            InstanceSelection selection = takeSelection();
            if (selection != null && directory != null) {
                directory.recordAttempt(selection, outcome);
            }
        }
    }

    private static long nanos(Duration duration) {
        try {
            return duration.toNanos();
        } catch (ArithmeticException exception) {
            return Long.MAX_VALUE;
        }
    }
}
