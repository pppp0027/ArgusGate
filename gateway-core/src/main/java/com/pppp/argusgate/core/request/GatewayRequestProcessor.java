package com.pppp.argusgate.core.request;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.Objects;

import com.pppp.argusgate.core.config.GatewayConfigSnapshot;
import com.pppp.argusgate.core.config.GatewayConfigStore;
import com.pppp.argusgate.core.error.GatewayErrorCode;
import com.pppp.argusgate.core.error.GatewayErrors;
import com.pppp.argusgate.core.error.GatewayException;
import com.pppp.argusgate.core.filter.AccessLogFilter;
import com.pppp.argusgate.core.filter.FilterChain;
import com.pppp.argusgate.core.filter.GatewayFilter;
import com.pppp.argusgate.core.invoker.ResilientUpstreamExecutor;
import com.pppp.argusgate.core.lifecycle.InFlightRequests;
import com.pppp.argusgate.core.observability.GatewayMetrics;
import com.pppp.argusgate.core.ratelimit.RateLimitHeaders;
import com.pppp.argusgate.core.stream.CancellationSource;
import com.pppp.argusgate.core.stream.ResponseStream;
import com.pppp.argusgate.core.stream.StreamResult;

public final class GatewayRequestProcessor {

    private final GatewayConfigStore configStore;
    private final FilterChain chain;
    private final GatewayErrors errors;
    private final InFlightRequests inFlight;
    private final GatewayMetrics metrics;

    public GatewayRequestProcessor(GatewayConfigStore configStore, List<GatewayFilter> filters,
                                   ResilientUpstreamExecutor executor, GatewayErrors errors,
                                   InFlightRequests inFlight, GatewayMetrics metrics) {
        this(configStore, filters, executor::execute, errors, inFlight, metrics);
    }

    public GatewayRequestProcessor(GatewayConfigStore configStore, List<GatewayFilter> filters,
                                   Function<RequestContext, CompletableFuture<GatewayResponse>> terminal,
                                   GatewayErrors errors, InFlightRequests inFlight, GatewayMetrics metrics) {
        this.configStore = configStore;
        this.errors = errors;
        this.inFlight = inFlight;
        this.metrics = metrics;
        this.chain = new FilterChain(filters, terminal, errors);
    }

    public GatewayConfigSnapshot snapshot() {
        return configStore.current();
    }

    public CompletableFuture<GatewayResponse> process(GatewayRequest request) {
        return process(request, snapshot());
    }

    public CompletableFuture<GatewayResponse> process(GatewayRequest request, GatewayConfigSnapshot snapshot) {
        return execute(new RequestContext(request, snapshot));
    }

    public CompletableFuture<GatewayResponse> reject(GatewayErrorCode code, String method, String target, String traceId) {
        return reject(code, method, target, traceId, snapshot());
    }

    public CompletableFuture<GatewayResponse> reject(GatewayErrorCode code, String method, String target,
                                                     String traceId, GatewayConfigSnapshot admission) {
        GatewayConfigSnapshot snapshot = admission == null ? snapshot() : admission;
        URI parsed = null;
        try {
            parsed = target == null ? null : URI.create(target);
        } catch (IllegalArgumentException ignored) {
            // Never log an unparsed request target, which may contain credentials or control characters.
        }
        GatewayRequest request = new GatewayRequest(method == null ? "-" : method, parsed, Map.of(),
                new byte[0], "unknown", traceId);
        var context = new RequestContext(request, code, snapshot);
        if (parsed != null && parsed.getRawPath() != null && !parsed.isAbsolute()
                && (code == GatewayErrorCode.PAYLOAD_TOO_LARGE || code == GatewayErrorCode.SERVICE_UNAVAILABLE)) {
            try {
                context.routeMatch(snapshot.routes().match(request.method(), parsed.getRawPath()));
            } catch (GatewayException unmatched) {
                // Keep the original admission error and the unmatched metric label.
            }
        }
        return execute(context);
    }

    public GatewayResponse error(GatewayErrorCode code, String traceId) {
        return errors.response(new RequestContext(new GatewayRequest("-", null, Map.of(),
                new byte[0], "unknown", traceId), configStore.current()), code);
    }

    /**
     * Single request boundary: the final response, however it was produced, receives the
     * rate-limit headers of the decision already made for this request. The context monitor
     * only guards settlement/cancellation ownership; completion and cancellation propagation
     * always execute outside the monitor.
     */
    private CompletableFuture<GatewayResponse> execute(RequestContext context) {
        InFlightRequests.Registration registration = inFlight.tryEnter();
        if (registration == null) {
            // Shutdown must not let a new request enter filters, executors or clients. The
            // terminal response still keeps the frozen access-log and request-metric contract.
            GatewayResponse response = errors.response(context, GatewayErrorCode.SERVICE_UNAVAILABLE);
            recordRequest(context, response, null);
            AccessLogFilter.logTerminal(context, response);
            return CompletableFuture.completedFuture(response);
        }
        try {
            CompletableFuture<GatewayResponse> output = executeTracked(context);
            registration.onCancel(() -> cancel(output, CancellationSource.SHUTDOWN));
            output.whenComplete((response, failure) -> {
                if (response == null || response.stream() == null) {
                    registration.close();
                } else {
                    ResponseStream stream = response.stream();
                    registration.onCancel(() -> stream.finish(StreamResult.CANCELLED, CancellationSource.SHUTDOWN));
                    stream.completion().thenAccept(result -> {
                        synchronized (context) {
                            if (result == StreamResult.CANCELLED) {
                                context.claimCancel(stream.cancellationSource());
                            } else {
                                context.claimSettlement();
                            }
                        }
                        recordRequest(context, response, result);
                        registration.close();
                    });
                }
            });
            return output;
        } catch (RuntimeException exception) {
            registration.close();
            throw exception;
        }
    }

    private CompletableFuture<GatewayResponse> executeTracked(RequestContext context) {
        CompletableFuture<GatewayResponse> stage = chain.execute(context);
        TrackedRequest output = new TrackedRequest(context, stage);
        stage.whenComplete((response, failure) -> {
            boolean cancelOutcome;
            synchronized (context) {
                if (context.cancelled() || (failure != null && GatewayErrors.unwrap(failure) instanceof CancellationException)) {
                    context.claimCancel();
                    cancelOutcome = true;
                } else {
                    output.streamHandoff = response != null && response.stream() != null;
                    if (!output.streamHandoff) {
                        context.claimSettlement();
                    }
                    cancelOutcome = false;
                }
            }
            if (cancelOutcome) {
                if (response != null && response.stream() != null) {
                    response.stream().finish(StreamResult.CANCELLED, context.cancellationSource());
                }
                recordRequest(context, null, StreamResult.CANCELLED);
            } else if (!output.streamHandoff) {
                recordRequest(context, response, null);
            }
            if (cancelOutcome) {
                output.finishCancel();
            } else if (failure != null) {
                output.completeExceptionally(failure);
            } else {
                output.complete(withRateLimitHeaders(context, response));
            }
        });
        return output;
    }

    /** Cancels an in-flight request while preserving the first cancellation cause. */
    public boolean cancel(CompletableFuture<GatewayResponse> output, CancellationSource source) {
        Objects.requireNonNull(output, "output");
        if (output instanceof TrackedRequest tracked) {
            return tracked.cancelWithSource(source == null ? CancellationSource.UNSPECIFIED : source);
        }
        return output.cancel(true);
    }

    private final class TrackedRequest extends CompletableFuture<GatewayResponse> {
        private final RequestContext context;
        private final CompletableFuture<GatewayResponse> stage;
        // Guarded by context. Cancellation after this point belongs to the stream, not the future.
        private boolean streamHandoff;

        TrackedRequest(RequestContext context, CompletableFuture<GatewayResponse> stage) {
            this.context = context;
            this.stage = stage;
        }

        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            return cancelWithSource(CancellationSource.UNSPECIFIED, mayInterruptIfRunning);
        }

        boolean cancelWithSource(CancellationSource source) {
            return cancelWithSource(source, true);
        }

        private boolean cancelWithSource(CancellationSource source, boolean mayInterruptIfRunning) {
            synchronized (context) {
                if (streamHandoff || isDone() || context.cancelled() || !context.claimCancel(source)) {
                    return false;
                }
            }
            if (!stage.isDone()) {
                stage.cancel(mayInterruptIfRunning);
            }
            finishCancel();
            return true;
        }

        boolean finishCancel() {
            return super.cancel(false);
        }
    }

    private void recordRequest(RequestContext context, GatewayResponse response, StreamResult result) {
        try {
            String route = context.routeMatch() == null ? "unmatched"
                    : context.routeMatch().route().routeId();
            String method = context.request().method();
            String cohort = context.grayCohort().logValue();
            boolean fallback = context.grayFallback();
            if (result != null) {
                String status = response != null && response.stream().committed()
                        ? Integer.toString(response.status()) : "-";
                String error = switch (result) {
                    case COMPLETED -> "none";
                    case CANCELLED -> "CANCELLED";
                    case ABORTED -> "STREAM_ABORTED";
                    case IDLE_TIMEOUT, MAX_DURATION -> "GATEWAY_TIMEOUT";
                };
                String outcome = switch (result) {
                    case COMPLETED -> "success";
                    case CANCELLED -> context.cancellationSource().outcome();
                    default -> "failure";
                };
                metrics.request(route, method, status, error, outcome, cohort, fallback, context.elapsedNanos());
                return;
            }
            if (response == null) {
                String errorCode = context.errorCode() == null ? "INTERNAL_ERROR" : context.errorCode().name();
                metrics.request(route, method, Integer.toString(GatewayErrorCode.INTERNAL_ERROR.status()),
                        errorCode, "failure", cohort, fallback, context.elapsedNanos());
                return;
            }
            String outcome = response.status() < 400 ? "success" : "failure";
            String errorCode = context.errorCode() == null ? "none" : context.errorCode().name();
            metrics.request(route, method, Integer.toString(response.status()), errorCode, outcome,
                    cohort, fallback, context.elapsedNanos());
        } catch (RuntimeException ignored) {
            // A metric failure must never change the response already produced for this request.
        }
    }

    private static GatewayResponse withRateLimitHeaders(RequestContext context, GatewayResponse response) {
        Map<String, String> rateLimitHeaders = context.rateLimitResponseHeaders();
        if (rateLimitHeaders == null) {
            return response;
        }
        Map<String, List<String>> headers = new LinkedHashMap<>(response.headers());
        RateLimitHeaders.replaceIn(headers, rateLimitHeaders);
        return response.withHeaders(headers);
    }

    public static String traceId(String candidate) {
        return candidate != null && candidate.matches("[A-Za-z0-9_-]{1,64}")
                ? candidate : UUID.randomUUID().toString();
    }
}
