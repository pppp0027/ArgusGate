package com.pppp.argusgate.core.llm;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import com.pppp.argusgate.core.error.GatewayErrorCode;
import com.pppp.argusgate.core.error.GatewayErrors;
import com.pppp.argusgate.core.error.GatewayException;
import com.pppp.argusgate.core.llm.quota.QuotaExceededException;
import com.pppp.argusgate.core.llm.quota.Reservation;
import com.pppp.argusgate.core.llm.quota.TokenQuota;
import com.pppp.argusgate.core.llm.transport.ProviderClient;
import com.pppp.argusgate.core.llm.transport.ProviderReply;
import com.pppp.argusgate.core.llm.transport.TransportFailure;
import com.pppp.argusgate.core.llm.transport.TransportFailure.Kind;
import com.pppp.argusgate.core.request.GatewayResponse;
import com.pppp.argusgate.core.request.RequestContext;
import com.pppp.argusgate.core.resilience.CircuitBreakerRegistry;
import com.pppp.argusgate.core.resilience.CircuitDecision;
import com.pppp.argusgate.core.resilience.CircuitOutcome;
import com.pppp.argusgate.core.resilience.CircuitResult;
import com.pppp.argusgate.core.stream.ResponseStream;
import com.pppp.argusgate.core.stream.StreamResult;
import com.pppp.argusgate.model.route.LlmModel;
import com.pppp.argusgate.model.route.Route;
import com.pppp.argusgate.model.route.UpstreamTarget;

/**
 * Shared runtime state machine for all LLM inference operations: deadline budget, atomic Redis
 * token/unit quota, route circuit breaker, primary-to-fallback failover before first byte,
 * streaming cancellation and accounting convergence.
 */
final class LlmExecutionSupport {
    private final ProviderRegistry providers;
    private final ProviderClient client;
    private final TokenQuota quota;
    private final CircuitBreakerRegistry circuits;
    private final ScheduledExecutorService timers;
    private final Clock clock;
    private final LlmMetrics metrics;

    LlmExecutionSupport(ProviderRegistry providers, ProviderClient client, TokenQuota quota,
                        CircuitBreakerRegistry circuits, ScheduledExecutorService timers,
                        Clock clock, LlmMetrics metrics) {
        this.providers = providers;
        this.client = client;
        this.quota = quota;
        this.circuits = circuits;
        this.timers = timers;
        this.clock = clock;
        this.metrics = metrics;
    }

    CompletableFuture<GatewayResponse> execute(RequestContext context, LlmOperation operation) {
        Route route = context.routeMatch().route();
        LlmOperation.ParsedRequest request = operation.parse(context.request(), (UpstreamTarget.Llm) route.target());
        return new Call(context, route, operation, request).start();
    }

    private final class Call {
        private final RequestContext context;
        private final Route route;
        private final LlmOperation operation;
        private final LlmOperation.ParsedRequest request;
        private final LlmModel model;
        private final LlmAccounting accounting;
        private final CompletableFuture<GatewayResponse> output = new CompletableFuture<>();
        private Reservation held;
        private CircuitDecision.Allowed admission;
        private CompletableFuture<ProviderReply> exchange;
        private ResponseStream stream;
        private ScheduledFuture<?> timeout;
        private long budget;
        private boolean finished;

        Call(RequestContext context, Route route, LlmOperation operation, LlmOperation.ParsedRequest request) {
            this.context = context;
            this.route = route;
            this.operation = operation;
            this.request = request;
            model = request.model();
            accounting = new LlmAccounting(context, operation, request, quota, timers, metrics);
        }

        CompletableFuture<GatewayResponse> start() {
            Duration duration = providers.provider(model.primary()).maxDuration();
            var policy = route.resiliencePolicy();
            if (policy != null && policy.timeout() != null && policy.timeout().compareTo(duration) < 0) {
                duration = policy.timeout();
            }
            budget = duration.toNanos();
            output.whenComplete((response, error) -> {
                if (output.isCancelled()) {
                    interrupt(StreamResult.CANCELLED);
                }
            });
            synchronized (this) {
                timeout = timers.schedule(() -> interrupt(StreamResult.MAX_DURATION),
                        budget - context.elapsedNanos(), TimeUnit.NANOSECONDS);
            }
            accounting.reserve(duration).whenComplete(this::reserved);
            return output;
        }

        private void reserved(Reservation reservation, Throwable failure) {
            if (failure != null || reservation == null) {
                GatewayException error = GatewayErrors.unwrap(failure) instanceof QuotaExceededException rejected
                        ? new GatewayException(GatewayErrorCode.LLM_QUOTA_EXCEEDED,
                                Map.of("Retry-After", Long.toString(rejected.retryAfterSeconds())))
                        : new GatewayException(GatewayErrorCode.SERVICE_UNAVAILABLE);
                finish(null, error, null);
                return;
            }
            CircuitDecision decision = null;
            synchronized (this) {
                if (!finished) {
                    held = reservation;
                    decision = circuits.admit(context.snapshot(), route.routeId(), clock.instant());
                    context.circuitState(decision.state());
                    if (decision instanceof CircuitDecision.Allowed allowed) {
                        admission = allowed;
                    }
                }
            }
            if (decision == null) {
                accounting.releaseLate(reservation);
            } else if (decision instanceof CircuitDecision.Rejected rejected) {
                context.circuitOutcome(CircuitOutcome.REJECTED);
                finish(null, new GatewayException(GatewayErrorCode.CIRCUIT_OPEN,
                        Map.of("Retry-After", Long.toString(Math.max(1, rejected.retryAfter().toSeconds())))), null);
            } else {
                dispatch(model.primary(), null);
            }
        }

        private void dispatch(LlmModel.Deployment deployment, String reason) {
            var provider = providers.provider(deployment);
            byte[] body;
            try {
                body = request.forDeployment(deployment, provider);
            } catch (GatewayException invalid) {
                finish(null, invalid, null);
                return;
            }
            CompletableFuture<ProviderReply> pending = null;
            synchronized (this) {
                if (finished || context.cancelled()) {
                    return;
                }
                long remaining = budget - context.elapsedNanos();
                long minimum = reason == null ? 1 : Math.min(TimeUnit.MILLISECONDS.toNanos(100),
                        provider.firstByteTimeout().toNanos());
                if (remaining >= minimum && held.expiresAtMillis() > clock.millis()
                        && provider.maxDuration().toNanos() >= minimum) {
                    if (reason != null && provider.maxDuration().toNanos() < remaining) {
                        timeout.cancel(false);
                        timeout = timers.schedule(() -> interrupt(StreamResult.MAX_DURATION),
                                provider.maxDuration().toNanos(), TimeUnit.NANOSECONDS);
                    }
                    context.upstreamAttempts(reason == null ? 1 : 2);
                    context.upstreamService(deployment.provider());
                    accounting.sent(provider, reason);
                    pending = client.send(
                            provider.endpoint(operation.endpointKind()),
                            provider.apiKey(),
                            provider.connectTimeout(),
                            provider.firstByteTimeout(),
                            provider.idleTimeout(),
                            body,
                            request.stream(),
                            accounting::event,
                            accounting::firstByte,
                            context.traceId(),
                            provider.maxResponseBytes(),
                            operation.sseTransform(provider));
                    exchange = pending;
                }
            }
            if (pending == null) {
                interrupt(StreamResult.MAX_DURATION);
            } else {
                pending.whenComplete((reply, failure) -> receive(reason == null, provider, reply, failure));
            }
        }

        private void receive(boolean primary, ProviderRegistry.Provider provider,
                             ProviderReply reply, Throwable failure) {
            if (reply != null) {
                accounting.providerStatus(reply.status());
            }
            if (failure != null) {
                Kind kind = GatewayErrors.unwrap(failure) instanceof TransportFailure error ? error.kind() : Kind.ABORTED;
                String reason = switch (kind) {
                    case CONNECT -> "connect";
                    case BEFORE_BODY -> "before_body";
                    case FIRST_BYTE_TIMEOUT -> "first_byte_timeout";
                    default -> null;
                };
                GatewayErrorCode code = switch (kind) {
                    case IDLE_TIMEOUT, FIRST_BYTE_TIMEOUT -> GatewayErrorCode.GATEWAY_TIMEOUT;
                    case PROTOCOL -> GatewayErrorCode.BAD_GATEWAY;
                    default -> GatewayErrorCode.SERVICE_UNAVAILABLE;
                };
                failed(primary, reason, code, kind == Kind.CONNECT);
            } else if (reply.status() < 200 || reply.status() >= 300) {
                int status = reply.status();
                boolean rejected = status >= 400 && status < 500 && status != 408;
                GatewayErrorCode code = switch (status) {
                    case 401, 403 -> GatewayErrorCode.BAD_GATEWAY;
                    case 408, 429 -> GatewayErrorCode.SERVICE_UNAVAILABLE;
                    default -> rejected ? GatewayErrorCode.BAD_REQUEST : GatewayErrorCode.SERVICE_UNAVAILABLE;
                };
                TokenUsage billed = operation.decodeErrorUsage(reply.body());
                if (billed != null && billed.total() > 0) {
                    accounting.usage(billed);
                    finish(null, new GatewayException(code), null);
                } else {
                    failed(primary, model.failover().statuses().contains(status) ? "http_" + status : null,
                            code, rejected || billed != null);
                }
            } else if (request.stream()) {
                openStream(primary, reply);
            } else {
                try {
                    var answer = operation.decodeSuccess(reply.body(), request, provider);
                    if (answer.usage() != null) {
                        accounting.usage(answer.usage());
                    }
                    finish(new GatewayResponse(200, Map.of("Content-Type", List.of("application/json"),
                            "X-ArgusGate-Deployment", role(primary)), answer.body()), null, null);
                } catch (GatewayException invalid) {
                    accounting.usage(operation.decodeErrorUsage(reply.body()));
                    finish(null, invalid, null);
                }
            }
        }

        private void failed(boolean primary, String reason, GatewayErrorCode code, boolean notBilled) {
            synchronized (this) {
                if (finished) {
                    return;
                }
                if (notBilled) {
                    accounting.notBilled();
                }
            }
            if (primary && reason != null && model.failover().enabled()) {
                dispatch(model.fallback(), reason);
            } else {
                finish(null, new GatewayException(code), null);
            }
        }

        private List<String> role(boolean primary) {
            return List.of(primary ? "primary" : "fallback");
        }

        private void openStream(boolean primary, ProviderReply reply) {
            synchronized (this) {
                if (finished) {
                    reply.cancel();
                    return;
                }
                stream = new ResponseStream(reply.events(), reply::cancel, result -> finish(null, null, result));
                accounting.streamOpened();
            }
            reply.failure().thenAccept(kind -> stream.finish(kind == Kind.IDLE_TIMEOUT
                    ? StreamResult.IDLE_TIMEOUT : StreamResult.ABORTED));
            if (!output.complete(GatewayResponse.streaming(Map.of(
                    "Content-Type", List.of("text/event-stream"), "Cache-Control", List.of("no-cache"),
                    "X-Accel-Buffering", List.of("no"), "X-ArgusGate-Deployment", role(primary)), stream))) {
                stream.finish(StreamResult.CANCELLED, context.cancellationSource());
            }
        }

        private void interrupt(StreamResult result) {
            finish(null, result == StreamResult.CANCELLED ? null
                    : new GatewayException(GatewayErrorCode.GATEWAY_TIMEOUT), null);
        }

        private void finish(GatewayResponse response, GatewayException error, StreamResult terminal) {
            ResponseStream active;
            synchronized (this) {
                if (finished) {
                    return;
                }
                active = stream;
                if (active == null || terminal != null) {
                    finished = true;
                    timeout.cancel(false);
                }
            }
            if (active != null && terminal == null) {
                active.finish(error == null ? StreamResult.CANCELLED : StreamResult.MAX_DURATION,
                        context.cancellationSource());
                return;
            }
            boolean cancelled = terminal == StreamResult.CANCELLED || (terminal == null && response == null && error == null);
            if (terminal == null && exchange != null && !exchange.isDone()) {
                exchange.cancel(true);
            }
            boolean success = response != null || terminal == StreamResult.COMPLETED;
            if (admission != null) {
                if (cancelled || exchange == null) {
                    context.circuitOutcome(CircuitOutcome.CANCELLED);
                    circuits.release(route.routeId(), admission);
                } else {
                    boolean available = success || error != null
                            && (error.code() == GatewayErrorCode.BAD_REQUEST
                            || error.code() == GatewayErrorCode.INVALID_CAPABILITY);
                    context.circuitOutcome(available ? CircuitOutcome.SUCCESS : CircuitOutcome.FAILURE);
                    circuits.record(route.routeId(), admission, available ? CircuitResult.SUCCESS : CircuitResult.FAILURE,
                            clock.instant());
                }
            }
            accounting.finish(held, error != null && error.code() == GatewayErrorCode.LLM_QUOTA_EXCEEDED,
                    cancelled ? "cancelled" : success ? "success" : "failure", terminal,
                    stream == null ? 0 : stream.firstWriteNanos());
            if (error != null) {
                output.completeExceptionally(error);
            } else if (response != null) {
                output.complete(response);
            }
        }
    }
}
