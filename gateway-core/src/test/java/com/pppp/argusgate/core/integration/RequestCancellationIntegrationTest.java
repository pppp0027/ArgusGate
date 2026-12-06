package com.pppp.argusgate.core.integration;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pppp.argusgate.core.config.GatewayConfigStore;
import com.pppp.argusgate.core.error.GatewayErrors;
import com.pppp.argusgate.core.invoker.HttpUpstreamInvoker;
import com.pppp.argusgate.core.invoker.ResilientUpstreamExecutor;
import com.pppp.argusgate.core.invoker.UpstreamTargetResolver;
import com.pppp.argusgate.core.registry.InstanceHealthSettings;
import com.pppp.argusgate.core.registry.ServiceDirectory;
import com.pppp.argusgate.core.registry.UpstreamInstance;
import com.pppp.argusgate.core.request.GatewayRequest;
import com.pppp.argusgate.core.request.GatewayRequestProcessor;
import com.pppp.argusgate.core.request.GatewayResponse;
import com.pppp.argusgate.core.resilience.CircuitBreakerRegistry;
import com.pppp.argusgate.core.resilience.CircuitState;
import com.pppp.argusgate.core.resilience.DelayScheduler;
import com.pppp.argusgate.core.route.RouteFilter;
import com.pppp.argusgate.model.auth.ApiKeyIdentity;
import com.pppp.argusgate.model.config.GatewayConfigCandidate;
import com.pppp.argusgate.model.route.AuthPolicy;
import com.pppp.argusgate.model.route.CircuitBreakerPolicy;
import com.pppp.argusgate.model.route.ResiliencePolicy;
import com.pppp.argusgate.model.route.Route;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@Timeout(10)
class RequestCancellationIntegrationTest {

    private static final Instant NOW = Instant.parse("2030-01-01T00:00:00Z");

    @Test
    void completionAndProcessorCancellationHaveTheSameSettlementOrder() throws Exception {
        Fixture fixture = new Fixture();
        CompletableFuture<GatewayResponse> output = fixture.processor.process(request());
        fixture.healthClock.pauseNext.set(true);
        Thread completion = new Thread(() -> fixture.exchange.complete(response(500)), "test-completion");
        AtomicBoolean cancelled = new AtomicBoolean();
        CountDownLatch cancelStarted = new CountDownLatch(1);
        Thread cancellation = new Thread(() -> {
            cancelStarted.countDown();
            cancelled.set(output.cancel(true));
        }, "test-cancellation");
        try {
            completion.start();
            assertThat(fixture.healthClock.entered.await(2, TimeUnit.SECONDS)).isTrue();
            cancellation.start();
            assertThat(cancelStarted.await(2, TimeUnit.SECONDS)).isTrue();
            await().atMost(Duration.ofSeconds(2)).until(() -> cancellation.getState() == Thread.State.BLOCKED);
            // Completion already owns settlement. Cancellation must not publish success while
            // health/circuit accounting is still pending behind the controlled clock.
            assertThat(output).isNotCancelled();
        } finally {
            fixture.healthClock.resume.countDown();
            completion.join(2000);
            cancellation.join(2000);
        }
        assertThat(completion.isAlive()).isFalse();
        assertThat(cancellation.isAlive()).isFalse();
        assertThat(cancelled).isFalse();
        assertThat(output.get(2, TimeUnit.SECONDS).status()).isEqualTo(500);
        assertThat(fixture.circuits.state("demo")).contains(CircuitState.OPEN);
        assertThat(fixture.directory.select("demo")).isEmpty();
    }

    @Test
    void cancellationBeforeCompletionDoesNotRecordFailureOrEjectInstance() {
        Fixture fixture = new Fixture();
        CompletableFuture<GatewayResponse> output = fixture.processor.process(request());
        assertThat(output.cancel(true)).isTrue();
        assertThat(output).isCancelled();
        assertThat(fixture.exchange).isCancelled();
        assertThat(fixture.exchange.complete(response(500))).isFalse();
        assertThat(fixture.circuits.state("demo")).contains(CircuitState.CLOSED);
        assertThat(fixture.directory.select("demo")).isPresent();
    }

    private static GatewayRequest request() {
        return new GatewayRequest("GET", URI.create("/echo"), Map.of(), new byte[0],
                "127.0.0.1", "cancel-race");
    }

    private static GatewayResponse response(int status) {
        return new GatewayResponse(status, Map.of(), new byte[0]);
    }

    private static final class Fixture {
        final PausingClock healthClock = new PausingClock();
        final ServiceDirectory directory = new ServiceDirectory(new InstanceHealthSettings(1,
                Duration.ofMillis(100), Duration.ofSeconds(1)), healthClock);
        final CircuitBreakerRegistry circuits = new CircuitBreakerRegistry();
        final CompletableFuture<GatewayResponse> exchange = new CompletableFuture<>();
        final GatewayRequestProcessor processor;

        Fixture() {
            Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
            Route route = new Route("demo", "/**", Set.of("GET"), URI.create("lb://demo"), 0,
                    AuthPolicy.NONE, null, new ResiliencePolicy(Duration.ofSeconds(1), null,
                    new CircuitBreakerPolicy(5, 1, 100, Duration.ofSeconds(1), 1)));
            GatewayConfigStore store = new GatewayConfigStore(new GatewayConfigCandidate(List.of(route), List.of()),
                    clock, true, null);
            store.onReconcile(circuits::reconcile);
            directory.replace("demo", List.of(new UpstreamInstance("demo", "only", "127.0.0.1",
                    12345, 1, true, true, "http")));
            HttpUpstreamInvoker invoker = mock(HttpUpstreamInvoker.class);
            when(invoker.invoke(any(), any(), nullable(ApiKeyIdentity.class), any(), any())).thenReturn(exchange);
            DelayScheduler unusedDelays = new DelayScheduler() {
                public CompletableFuture<Void> schedule(Duration delay) {
                    throw new AssertionError("this fixture does not configure retries");
                }
                public void close() { }
            };
            ResilientUpstreamExecutor executor = new ResilientUpstreamExecutor(invoker,
                    new UpstreamTargetResolver(directory), directory, circuits, unusedDelays,
                    Duration.ofSeconds(1), clock);
            processor = new GatewayRequestProcessor(store, List.of(new RouteFilter()), executor,
                    new GatewayErrors(new ObjectMapper()));
        }
    }

    private static final class PausingClock extends Clock {
        final AtomicBoolean pauseNext = new AtomicBoolean();
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch resume = new CountDownLatch(1);

        public ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(ZoneId zone) { return this; }
        public Instant instant() {
            if (pauseNext.compareAndSet(true, false)) {
                entered.countDown();
                try {
                    if (!resume.await(3, TimeUnit.SECONDS)) {
                        throw new AssertionError("health feedback was not released");
                    }
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(exception);
                }
            }
            return NOW;
        }
    }
}
