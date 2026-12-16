package com.pppp.argusgate.core.server;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pppp.argusgate.core.config.GatewayConfigStore;
import com.pppp.argusgate.core.config.GatewayProperties;
import com.pppp.argusgate.core.error.GatewayErrors;
import com.pppp.argusgate.core.filter.AccessLogFilter;
import com.pppp.argusgate.core.filter.GatewayFilter;
import com.pppp.argusgate.core.invoker.HttpHeaderPolicy;
import com.pppp.argusgate.core.invoker.HttpUpstreamInvoker;
import com.pppp.argusgate.core.invoker.ResilientUpstreamExecutor;
import com.pppp.argusgate.core.invoker.UpstreamTargetResolver;
import com.pppp.argusgate.core.dependency.DependencyStateRegistry;
import com.pppp.argusgate.core.lifecycle.GatewayLifecycleState;
import com.pppp.argusgate.core.lifecycle.InFlightRequests;
import com.pppp.argusgate.core.management.GatewayReadinessHealthIndicator;
import com.pppp.argusgate.core.observability.GatewayMetrics;
import com.pppp.argusgate.core.registry.ServiceDirectory;
import com.pppp.argusgate.core.request.GatewayRequestProcessor;
import com.pppp.argusgate.core.request.GatewayResponse;
import com.pppp.argusgate.core.resilience.BackoffCalculator;
import com.pppp.argusgate.core.resilience.CircuitBreakerRegistry;
import com.pppp.argusgate.core.resilience.DelayScheduler;
import com.pppp.argusgate.core.route.RouteFilter;
import com.pppp.argusgate.model.config.GatewayConfigCandidate;
import com.pppp.argusgate.model.route.AuthPolicy;
import com.pppp.argusgate.model.route.Route;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.actuate.health.Status;

import static org.assertj.core.api.Assertions.assertThat;

class GracefulShutdownIntegrationTest {

    private final InFlightRequests inFlight = new InFlightRequests();
    private final GatewayLifecycleState lifecycle = new GatewayLifecycleState();
    private final List<MetricRequest> requests = new CopyOnWriteArrayList<>();
    private final GatewayMetrics metrics = new GatewayMetrics() {
        @Override
        public void request(String route, String method, String status, String errorCode,
                            String outcome, String cohort, boolean fallback, long durationNanos) {
            requests.add(new MetricRequest(status, errorCode, outcome));
        }
    };
    private final Logger accessLog = (Logger) LoggerFactory.getLogger(AccessLogFilter.class);
    private final ListAppender<ILoggingEvent> logEvents = new ListAppender<>();
    private NettyHttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop();
        }
        accessLog.detachAppender(logEvents);
        logEvents.stop();
    }

    @Test
    void readinessTurnsDownImmediatelyWhileInFlightRequestsDrain() throws Exception {
        CompletableFuture<GatewayResponse> pending = new CompletableFuture<>();
        CountDownLatch entered = new CountDownLatch(1);
        start((context, chain) -> {
            entered.countDown();
            return pending;
        });

        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        CompletableFuture<HttpResponse<Void>> response = client.sendAsync(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/slow")).GET().build(),
                HttpResponse.BodyHandlers.discarding());
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(inFlight.size()).isEqualTo(1);

        GatewayReadinessHealthIndicator readiness = new GatewayReadinessHealthIndicator(
                lifecycle, store(), new DependencyStateRegistry(), null);
        assertThat(readiness.health().getStatus()).isEqualTo(Status.UP);

        Thread stopper = stopInBackground();
        awaitPhase(GatewayLifecycleState.Phase.STOPPING);
        assertThat(inFlight.tryEnter()).isNull();
        assertThat(readiness.health().getStatus()).isEqualTo(Status.DOWN);
        assertThat(readiness.health().getDetails()).containsEntry("reason", "shutting_down");
        assertThat(inFlight.size()).isEqualTo(1);

        pending.complete(new GatewayResponse(200, java.util.Map.of(), new byte[0]));
        stopper.join(5_000);
        assertThat(stopper.isAlive()).isFalse();
        assertThat(lifecycle.phase()).isEqualTo(GatewayLifecycleState.Phase.STOPPED);
        assertThat(inFlight.size()).isZero();
        response.cancel(true);
    }

    @Test
    void shutdownTimeoutForceCancelsUnfinishedRequestsAndStaysBounded() throws Exception {
        CompletableFuture<GatewayResponse> pending = new CompletableFuture<>();
        CountDownLatch entered = new CountDownLatch(1);
        start((context, chain) -> {
            entered.countDown();
            return pending;
        });
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        CompletableFuture<HttpResponse<Void>> response = client.sendAsync(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/slow")).GET().build(),
                HttpResponse.BodyHandlers.discarding());
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

        long started = System.nanoTime();
        Thread stopper = stopInBackground();
        stopper.join(5_000);
        Duration elapsed = Duration.ofNanos(System.nanoTime() - started);

        assertThat(stopper.isAlive()).isFalse();
        assertThat(elapsed).isGreaterThanOrEqualTo(Duration.ofMillis(900))
                .isLessThan(Duration.ofSeconds(5));
        assertThat(pending).isCancelled();
        assertThat(lifecycle.phase()).isEqualTo(GatewayLifecycleState.Phase.STOPPED);
        assertThat(inFlight.size()).isZero();
        Awaitility.await().atMost(Duration.ofSeconds(3)).until(response::isDone);
        assertThat(response).isCompletedExceptionally();
        assertThat(requests).containsExactly(new MetricRequest("-", "CANCELLED", "shutdown_cancelled"));
        assertThat(logEvents.list).singleElement().satisfies(event -> assertThat(event.getFormattedMessage())
                .contains("status=499", "errorCode=-", "outcome=shutdown_cancelled"));
    }

    private void start(GatewayFilter slowFilter) {
        logEvents.start();
        accessLog.addAppender(logEvents);
        GatewayProperties properties = new GatewayProperties();
        properties.getServer().setPort(0);
        properties.getLifecycle().setShutdownTimeout(Duration.ofSeconds(1));
        ServiceDirectory directory = new ServiceDirectory();
        CircuitBreakerRegistry circuits = new CircuitBreakerRegistry();
        GatewayConfigStore store = store();
        store.onReconcile(circuits::reconcile);
        DelayScheduler noRetries = new DelayScheduler() {
            @Override
            public CompletableFuture<Void> schedule(Duration delay) {
                throw new AssertionError("retries are not used by this test");
            }

            @Override
            public void close() {
            }
        };
        ResilientUpstreamExecutor executor = new ResilientUpstreamExecutor(
                new HttpUpstreamInvoker(HttpClient.newHttpClient(), Duration.ofSeconds(1), new HttpHeaderPolicy()),
                new UpstreamTargetResolver(directory), directory, circuits, noRetries,
                Duration.ofSeconds(1), Clock.systemUTC(), System::nanoTime, new BackoffCalculator(() -> 0.5),
                GatewayMetrics.NOOP);
        GatewayRequestProcessor processor = new GatewayRequestProcessor(store,
                List.of(new AccessLogFilter(), new RouteFilter(), slowFilter), executor,
                new GatewayErrors(new ObjectMapper()), inFlight, metrics);
        server = new NettyHttpServer(properties, processor, inFlight, lifecycle);
        server.start();
    }

    private Thread stopInBackground() {
        Thread thread = new Thread(server::stop, "shutdown-test");
        thread.start();
        return thread;
    }

    private void awaitPhase(GatewayLifecycleState.Phase phase) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (System.nanoTime() < deadline) {
            if (lifecycle.phase() == phase) {
                return;
            }
            Thread.sleep(5);
        }
        throw new AssertionError("lifecycle did not reach " + phase);
    }

    private record MetricRequest(String status, String errorCode, String outcome) { }

    private GatewayConfigStore store() {
        Route route = new Route("slow", "/slow", Set.of("GET"), URI.create("http://localhost"), 0, AuthPolicy.NONE);
        return new GatewayConfigStore(new GatewayConfigCandidate(List.of(route), List.of()), Clock.systemUTC());
    }
}
