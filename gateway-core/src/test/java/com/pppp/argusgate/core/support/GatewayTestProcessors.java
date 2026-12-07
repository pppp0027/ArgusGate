package com.pppp.argusgate.core.support;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import com.pppp.argusgate.core.config.GatewayConfigStore;
import com.pppp.argusgate.core.error.GatewayErrors;
import com.pppp.argusgate.core.filter.GatewayFilter;
import com.pppp.argusgate.core.invoker.HttpUpstreamInvoker;
import com.pppp.argusgate.core.invoker.ResilientUpstreamExecutor;
import com.pppp.argusgate.core.invoker.UpstreamTargetResolver;
import com.pppp.argusgate.core.lifecycle.InFlightRequests;
import com.pppp.argusgate.core.observability.GatewayMetrics;
import com.pppp.argusgate.core.registry.ServiceDirectory;
import com.pppp.argusgate.core.request.GatewayRequestProcessor;
import com.pppp.argusgate.core.resilience.BackoffCalculator;
import com.pppp.argusgate.core.resilience.CircuitBreakerRegistry;
import com.pppp.argusgate.core.resilience.DelayScheduler;

/** Shares production terminal assembly for tests that do not configure retries. */
public final class GatewayTestProcessors {

    private static final DelayScheduler NO_RETRIES = new DelayScheduler() {
        @Override
        public CompletableFuture<Void> schedule(Duration delay) {
            throw new AssertionError("retry scheduling requires a dedicated test fixture");
        }

        @Override
        public void close() {
        }
    };

    private GatewayTestProcessors() {
    }

    public static GatewayRequestProcessor create(GatewayConfigStore store, List<GatewayFilter> filters,
                                                  HttpUpstreamInvoker invoker, Duration responseTimeout,
                                                  GatewayErrors errors) {
        return create(store, filters, invoker, responseTimeout, errors, new ServiceDirectory());
    }

    public static GatewayRequestProcessor create(GatewayConfigStore store, List<GatewayFilter> filters,
                                                  HttpUpstreamInvoker invoker, Duration responseTimeout,
                                                  GatewayErrors errors, ServiceDirectory directory) {
        return create(store, filters, invoker, responseTimeout, errors, directory, new InFlightRequests());
    }

    public static GatewayRequestProcessor create(GatewayConfigStore store, List<GatewayFilter> filters,
                                                  HttpUpstreamInvoker invoker, Duration responseTimeout,
                                                  GatewayErrors errors, ServiceDirectory directory,
                                                  InFlightRequests inFlight) {
        return create(store, filters, invoker, responseTimeout, errors, directory, inFlight, GatewayMetrics.NOOP);
    }

    public static GatewayRequestProcessor create(GatewayConfigStore store, List<GatewayFilter> filters,
                                                  HttpUpstreamInvoker invoker, Duration responseTimeout,
                                                  GatewayErrors errors, ServiceDirectory directory,
                                                  InFlightRequests inFlight, GatewayMetrics metrics) {
        CircuitBreakerRegistry circuits = new CircuitBreakerRegistry();
        store.onReconcile(circuits::reconcile);
        ResilientUpstreamExecutor executor = new ResilientUpstreamExecutor(invoker,
                new UpstreamTargetResolver(directory), directory, circuits, NO_RETRIES,
                responseTimeout, Clock.systemUTC(), System::nanoTime, new BackoffCalculator(() -> 0.5),
                metrics);
        return new GatewayRequestProcessor(store, filters, executor, errors, inFlight, metrics);
    }
}
