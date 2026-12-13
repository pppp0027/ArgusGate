package com.pppp.argusgate.core.filter;

import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

import com.pppp.argusgate.core.error.GatewayErrorCode;
import com.pppp.argusgate.core.error.GatewayErrors;
import com.pppp.argusgate.core.request.GatewayResponse;
import com.pppp.argusgate.core.request.RequestContext;
import com.pppp.argusgate.core.stream.StreamResult;

public final class FilterChain {

    private final List<GatewayFilter> filters;
    private final Function<RequestContext, CompletableFuture<GatewayResponse>> terminal;
    private final GatewayErrors errors;

    public FilterChain(List<GatewayFilter> filters,
                       Function<RequestContext, CompletableFuture<GatewayResponse>> terminal, GatewayErrors errors) {
        this.filters = List.copyOf(filters);
        this.terminal = terminal;
        this.errors = errors;
    }

    public CompletableFuture<GatewayResponse> execute(RequestContext context) {
        return new Invocation(context, 0, new AtomicBoolean()).next();
    }

    private final class Invocation implements GatewayFilter.Chain {

        private final RequestContext context;
        private final int index;
        private final AtomicBoolean duplicate;
        private final AtomicBoolean invoked = new AtomicBoolean();
        private volatile boolean cancelled;
        private volatile CompletableFuture<GatewayResponse> result;
        private volatile CompletableFuture<GatewayResponse> stage;
        private volatile Invocation child;

        private Invocation(RequestContext context, int index, AtomicBoolean duplicate) {
            this.context = context;
            this.index = index;
            this.duplicate = duplicate;
        }

        @Override
        public CompletableFuture<GatewayResponse> next() {
            if (cancelled) {
                return CompletableFuture.failedFuture(new CancellationException());
            }
            if (!invoked.compareAndSet(false, true)) {
                duplicate.set(true);
                GatewayResponse error = errors.response(context, GatewayErrorCode.INTERNAL_ERROR);
                if (result != null) {
                    result.complete(error);
                }
                cancelStage();
                return CompletableFuture.completedFuture(error);
            }
            CompletableFuture<GatewayResponse> output = new CompletableFuture<>();
            result = output;
            output.whenComplete((response, failure) -> {
                if (output.isCancelled()) {
                    cancel();
                }
            });
            try {
                child = index < filters.size() ? new Invocation(context, index + 1, duplicate) : null;
                try {
                    stage = index == filters.size() ? terminal.apply(context) : filters.get(index).filter(context, child);
                } catch (RuntimeException exception) {
                    // Invocation failures use the same mapping and cancellation path as failed futures.
                    stage = CompletableFuture.failedFuture(exception);
                    if (child != null) {
                        child.cancel();
                    }
                }
                if (stage == null) {
                    throw new IllegalStateException("filter returned no future");
                }
                stage.whenComplete((response, failure) -> {
                    if (output.isDone()) {
                        if (response != null && response.stream() != null) {
                            response.stream().finish(StreamResult.CANCELLED);
                        }
                        return;
                    }
                    if (failure != null && GatewayErrors.unwrap(failure) instanceof CancellationException) {
                        output.cancel(false);
                        return;
                    }
                    GatewayResponse resolved = duplicate.get() || (response == null && failure == null)
                            ? errors.response(context, GatewayErrorCode.INTERNAL_ERROR)
                            : failure == null ? response : errors.failure(context, failure, index == filters.size());
                    if (!output.complete(index == 0 ? errors.withTraceId(context, resolved) : resolved)
                            && resolved.stream() != null) {
                        resolved.stream().finish(StreamResult.CANCELLED);
                    }
                });
            } catch (RuntimeException exception) {
                output.complete(errors.failure(context, exception, false));
                cancelStage();
            }
            if (cancelled) {
                cancel();
            }
            return output;
        }

        private void cancel() {
            cancelled = true;
            if (result != null) {
                result.cancel(true);
            }
            cancelStage();
        }

        private void cancelStage() {
            if (stage != null) {
                stage.cancel(true);
            }
            if (child != null) {
                child.cancel();
            }
        }
    }
}
