package com.pppp.argusgate.core.invoker;

import java.time.Clock;
import java.time.Duration;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.LongSupplier;

import com.pppp.argusgate.core.error.GatewayErrorCode;
import com.pppp.argusgate.core.error.GatewayException;
import com.pppp.argusgate.core.registry.InstanceSelection;
import com.pppp.argusgate.core.registry.ServiceDirectory;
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

    private final HttpUpstreamInvoker invoker;
    private final UpstreamTargetResolver resolver;
    private final ServiceDirectory directory;
    private final CircuitBreakerRegistry circuits;
    private final DelayScheduler delays;
    private final Duration defaultTimeout;
    private final Clock clock;
    private final LongSupplier nanoTime;
    private final BackoffCalculator backoff;

    public ResilientUpstreamExecutor(HttpUpstreamInvoker invoker, UpstreamTargetResolver resolver,
                                     ServiceDirectory directory, CircuitBreakerRegistry circuits,
                                     DelayScheduler delays, Duration defaultTimeout, Clock clock) {
        this(invoker, resolver, directory, circuits, delays, defaultTimeout, clock, System::nanoTime,
                new BackoffCalculator(() -> ThreadLocalRandom.current().nextDouble()));
    }

    public ResilientUpstreamExecutor(HttpUpstreamInvoker invoker, UpstreamTargetResolver resolver,
                                     ServiceDirectory directory, CircuitBreakerRegistry circuits,
                                     DelayScheduler delays, Duration defaultTimeout, Clock clock,
                                     LongSupplier nanoTime, BackoffCalculator backoff) {
        if (invoker == null || resolver == null || circuits == null || delays == null || defaultTimeout == null
                || clock == null || nanoTime == null || backoff == null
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
    }

    public CompletableFuture<GatewayResponse> execute(RequestContext context) {
        if (context == null || context.routeMatch() == null) {
            return CompletableFuture.failedFuture(new GatewayException(GatewayErrorCode.INTERNAL_ERROR));
        }
        synchronized (context) {
            if (context.cancelled()) {
                return CompletableFuture.failedFuture(new CancellationException());
            }
            return start(context);
        }
    }

    private CompletableFuture<GatewayResponse> start(RequestContext context) {
        long started = nanoTime.getAsLong();
        Route route = context.routeMatch().route();
        if (route.target() instanceof UpstreamTarget.Service service) {
            context.upstreamService(service.serviceName());
        }
        ResiliencePolicy policy = route.resiliencePolicy();
        Duration timeout = policy != null && policy.timeout() != null ? policy.timeout() : defaultTimeout;
        RetryPolicy retry = policy == null ? null : policy.retry();
        int maxAttempts = retry == null ? 1 : retry.maxAttempts();
        long budget = nanos(backoff.totalBudget(timeout, maxAttempts, retry));
        CircuitDecision decision = policy != null && policy.circuitBreaker() != null
                ? circuits.admit(context.snapshot(), route.routeId(), clock.instant()) : new CircuitDecision.Untracked();
        context.circuitState(decision.state());
        if (decision instanceof CircuitDecision.Rejected rejected) {
            context.circuitOutcome(CircuitOutcome.REJECTED);
            return CompletableFuture.failedFuture(new GatewayException(GatewayErrorCode.CIRCUIT_OPEN,
                    Map.of("Retry-After", Long.toString(Math.max(1, rejected.retryAfter().toSeconds())))));
        }
        Run run = new Run(context, route, timeout, retry, maxAttempts, budget, started,
                decision instanceof CircuitDecision.Allowed allowed ? allowed : null);
        run.attempt();
        return run.result;
    }

    /**
     * Dispatch, completion and processor cancellation share the request context monitor. A cancel
     * cannot slip between the last check and sendAsync, or become externally successful before a
     * completion that already owns settlement has finished its downstream accounting.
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
        private final Set<String> tried = new HashSet<>();
        private final CompletableFuture<GatewayResponse> result = new CompletableFuture<>() {
            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                synchronized (context) {
                    if (finished) {
                        return isCancelled();
                    }
                    finished = true;
                    if (admission != null) {
                        circuits.release(route.routeId(), admission);
                        context.circuitOutcome(CircuitOutcome.CANCELLED);
                    }
                    releaseSelection(AttemptOutcome.CANCELLED);
                    CompletableFuture<?> operation = activeOperation;
                    activeOperation = null;
                    if (operation != null) {
                        operation.cancel(mayInterruptIfRunning);
                    }
                    return super.cancel(mayInterruptIfRunning);
                }
            }
        };
        private CompletableFuture<?> activeOperation;
        private InstanceSelection activeSelection;
        private int attempts;
        private boolean usedProbe;
        private boolean finished;
        private GatewayResponse lastResponse;
        private Throwable lastFailure;
        private CircuitResult lastResult = CircuitResult.NOT_RECORDED;

        private Run(RequestContext context, Route route, Duration timeout, RetryPolicy retry,
                    int maxAttempts, long budget, long started, CircuitDecision.Allowed admission) {
            this.context = context;
            this.route = route;
            this.timeoutNanos = nanos(timeout);
            this.retry = retry;
            this.maxAttempts = maxAttempts;
            this.budgetNanos = budget;
            this.startedNanos = started;
            this.admission = admission;
        }

        private void attempt() {
            synchronized (context) {
                attemptUnderLock();
            }
        }

        private void attemptUnderLock() {
            if (finished) {
                return;
            }
            if (context.cancelled()) {
                result.cancel(true);
                return;
            }
            try {
                long remaining = remaining();
                if (remaining <= 0) {
                    finishLast();
                    return;
                }
                var target = resolver.resolveForAttempt(route, context, tried, clock.instant(), !usedProbe);
                if (target.isEmpty()) {
                    if (attempts == 0) {
                        finish(null, new GatewayException(GatewayErrorCode.SERVICE_UNAVAILABLE),
                                CircuitResult.NOT_RECORDED);
                    } else {
                        finishLast();
                    }
                    return;
                }
                ResolvedTarget resolved = target.get();
                activeSelection = resolved.selection();
                // Selection and URI construction also consume the total deadline.
                remaining = remaining();
                if (remaining <= 0) {
                    releaseSelection(AttemptOutcome.NOT_RECORDED);
                    finishLast();
                    return;
                }
                CompletableFuture<GatewayResponse> exchange = invoker.invoke(context.routeMatch(), context.request(),
                        context.identity(), resolved.base(), Duration.ofNanos(Math.min(timeoutNanos, remaining)));
                if (exchange == null) {
                    throw new IllegalStateException("upstream attempt returned no future");
                }
                attempts++;
                context.upstreamAttempts(attempts);
                context.upstreamInstance(resolved.instance() == null ? null : resolved.instance().instanceId());
                if (resolved.instance() != null) {
                    tried.add(resolved.instance().instanceId());
                    usedProbe |= resolved.selection().probe();
                }
                activeOperation = exchange;
                exchange.whenComplete(this::onAttemptComplete);
            } catch (RuntimeException exception) {
                releaseSelection(AttemptOutcome.NOT_RECORDED);
                finishInternal();
            }
        }

        private void onAttemptComplete(GatewayResponse response, Throwable failure) {
            synchronized (context) {
                completeUnderLock(response, failure);
            }
        }

        private void completeUnderLock(GatewayResponse response, Throwable failure) {
            if (finished) {
                return;
            }
            if (context.cancelled()) {
                result.cancel(true);
                return;
            }
            activeOperation = null;
            try {
                boolean transientFailure;
                if (failure == null && response != null) {
                    releaseSelection(response.status() < 500 ? AttemptOutcome.SUCCESS : AttemptOutcome.FAILURE);
                    lastResult = response.status() < 500 ? CircuitResult.SUCCESS : CircuitResult.FAILURE;
                    lastResponse = response;
                    lastFailure = null;
                    transientFailure = RetryDecision.statusRetryable(response.status());
                } else {
                    AttemptFailureKind kind = UpstreamFailureClassifier.classify(failure);
                    if (!kind.upstreamFailure()) {
                        releaseSelection(AttemptOutcome.NOT_RECORDED);
                        finishInternal();
                        return;
                    }
                    releaseSelection(AttemptOutcome.FAILURE);
                    lastResult = CircuitResult.FAILURE;
                    lastResponse = null;
                    lastFailure = failure;
                    transientFailure = RetryDecision.failureRetryable(kind);
                }
                if (transientFailure && retry != null && attempts < maxAttempts
                        && RetryDecision.methodSafeToRetry(context.request().method())) {
                    scheduleRetry();
                } else {
                    finishLast();
                }
            } catch (RuntimeException exception) {
                releaseSelection(AttemptOutcome.NOT_RECORDED);
                finishInternal();
            }
        }

        private void scheduleRetry() {
            Duration wait = backoff.jitter(backoff.base(attempts, retry));
            if (remaining() <= nanos(wait)) {
                finishLast();
                return;
            }
            CompletableFuture<Void> delay;
            try {
                delay = delays.schedule(wait);
            } catch (RuntimeException exception) {
                finishLast();
                return;
            }
            activeOperation = delay;
            delay.whenComplete((ignored, failure) -> {
                synchronized (context) {
                    if (finished) {
                        return;
                    }
                    activeOperation = null;
                    if (failure == null) {
                        attempt();
                    } else {
                        finishLast();
                    }
                }
            });
        }

        private long remaining() {
            return budgetNanos - (nanoTime.getAsLong() - startedNanos);
        }

        private void finishLast() {
            if (lastResponse == null && lastFailure == null) {
                finish(null, new GatewayException(GatewayErrorCode.GATEWAY_TIMEOUT), CircuitResult.NOT_RECORDED);
            } else {
                finish(lastResponse, lastFailure, lastResult);
            }
        }

        private void finishInternal() {
            finish(null, new GatewayException(GatewayErrorCode.INTERNAL_ERROR), CircuitResult.NOT_RECORDED);
        }

        private void finish(GatewayResponse response, Throwable failure, CircuitResult outcome) {
            if (finished) {
                return;
            }
            finished = true;
            if (admission != null) {
                circuits.record(route.routeId(), admission, outcome, clock.instant());
                context.circuitOutcome(switch (outcome) {
                    case SUCCESS -> CircuitOutcome.SUCCESS;
                    case FAILURE -> CircuitOutcome.FAILURE;
                    case NOT_RECORDED -> CircuitOutcome.NOT_APPLICABLE;
                });
            }
            if (failure == null) {
                result.complete(response);
            } else {
                result.completeExceptionally(failure);
            }
        }

        private void releaseSelection(AttemptOutcome outcome) {
            InstanceSelection selection = activeSelection;
            activeSelection = null;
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
