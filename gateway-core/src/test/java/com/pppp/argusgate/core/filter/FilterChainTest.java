package com.pppp.argusgate.core.filter;

import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Set;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pppp.argusgate.core.config.GatewayConfigCompiler;
import com.pppp.argusgate.model.config.GatewayConfigCandidate;
import com.pppp.argusgate.model.route.AuthPolicy;
import com.pppp.argusgate.model.route.Route;
import com.pppp.argusgate.core.error.GatewayErrors;
import com.pppp.argusgate.core.error.GatewayErrorCode;
import com.pppp.argusgate.core.error.GatewayException;
import com.pppp.argusgate.core.request.GatewayRequest;
import com.pppp.argusgate.core.request.GatewayResponse;
import com.pppp.argusgate.core.request.RequestContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class FilterChainTest {

    @Test
    void executesInExplicitOrderAndUnwindsResponseProcessing() {
        List<String> events = new ArrayList<>();
        GatewayFilter outer = (context, chain) -> {
            events.add("outer-before");
            return chain.next().thenApply(response -> {
                events.add("outer-after");
                return new GatewayResponse(201, response.headers(), response.body());
            });
        };
        GatewayFilter inner = (context, chain) -> {
            events.add("inner-before");
            return chain.next().thenApply(response -> {
                events.add("inner-after");
                return response;
            });
        };
        FilterChain chain = new FilterChain(List.of(outer, inner), context -> {
            events.add("upstream");
            return CompletableFuture.completedFuture(new GatewayResponse(200, Map.of(), new byte[0]));
        }, new GatewayErrors(new ObjectMapper()));

        GatewayResponse response = chain.execute(context()).join();

        assertThat(response.status()).isEqualTo(201);
        assertThat(response.headers()).containsEntry("X-Trace-Id", List.of("filter-test"));
        assertThat(events).containsExactly("outer-before", "inner-before", "upstream", "inner-after", "outer-after");
    }

    @Test
    void shortCircuitSkipsLaterFiltersAndTerminal() {
        AtomicInteger downstream = new AtomicInteger();
        GatewayFilter shortCircuit = (context, next) -> CompletableFuture.completedFuture(response(202));
        GatewayFilter later = (context, next) -> {
            downstream.incrementAndGet();
            return next.next();
        };
        FilterChain chain = new FilterChain(List.of(shortCircuit, later), context -> {
            downstream.incrementAndGet();
            return CompletableFuture.completedFuture(response(200));
        }, new GatewayErrors(new ObjectMapper()));
        GatewayResponse result = chain.execute(context()).join();
        assertThat(result.status()).isEqualTo(202);
        assertThat(result.headers()).containsEntry("X-Trace-Id", List.of("filter-test"));
        assertThat(downstream.get()).isZero();
    }

    @Test
    void synchronousAndAsynchronousExceptionsShareErrorMapping() {
        List<GatewayFilter> failures = List.of((context, next) -> {
            throw new GatewayException(GatewayErrorCode.UNAUTHORIZED);
        }, (context, next) -> CompletableFuture.failedFuture(
                new CompletionException(new GatewayException(GatewayErrorCode.UNAUTHORIZED))));
        for (GatewayFilter failure : failures) {
            FilterChain chain = new FilterChain(List.of(failure), context -> {
                throw new AssertionError("terminal must not run");
            }, new GatewayErrors(new ObjectMapper()));
            GatewayResponse result = chain.execute(context()).join();
            assertThat(result.status()).isEqualTo(401);
            assertThat(result.headers()).containsEntry("WWW-Authenticate", List.of("ApiKey realm=\"ArgusGate\""))
                    .containsEntry("X-Trace-Id", List.of("filter-test"));
        }
    }

    @Test
    void unexpectedFilterFailureReturns500WithoutExposingDetails() {
        FilterChain chain = new FilterChain(List.of((context, next) -> {
            throw new IllegalStateException("test-only-private-details");
        }), context -> CompletableFuture.completedFuture(response(200)), new GatewayErrors(new ObjectMapper()));
        GatewayResponse result = chain.execute(context()).join();
        assertThat(result.status()).isEqualTo(500);
        assertThat(new String(result.body(), java.nio.charset.StandardCharsets.UTF_8))
                .contains("INTERNAL_ERROR").doesNotContain("test-only-private-details");
    }

    @Test
    void synchronousTerminalFailureReturns502() throws Exception {
        FilterChain chain = new FilterChain(List.of(), context -> {
            throw new CompletionException(new ConnectException("test-only-connection-failure"));
        }, new GatewayErrors(new ObjectMapper()));

        GatewayResponse result = chain.execute(context()).join();

        assertThat(result.status()).isEqualTo(502);
        assertThat(new ObjectMapper().readTree(result.body()).get("code").asText()).isEqualTo("BAD_GATEWAY");
    }

    @ParameterizedTest
    @MethodSource("terminalFailures")
    void terminalFailureMappingDoesNotDependOnDeliveryMode(RuntimeException failure, int status, String code)
            throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        for (boolean synchronous : List.of(true, false)) {
            FilterChain chain = new FilterChain(List.of(), context -> {
                if (synchronous) {
                    throw failure;
                }
                return CompletableFuture.failedFuture(failure);
            }, new GatewayErrors(mapper));
            RequestContext context = context();

            GatewayResponse result = chain.execute(context).join();

            assertThat(result.status()).isEqualTo(status);
            assertThat(mapper.readTree(result.body()).get("code").asText()).isEqualTo(code);
            assertThat(mapper.readTree(result.body()).get("traceId").asText()).isEqualTo("filter-test");
            assertThat(result.headers()).containsEntry("X-Trace-Id", List.of("filter-test"));
            assertThat(context.errorCode().name()).isEqualTo(code);
            assertThat(new String(result.body(), StandardCharsets.UTF_8)).doesNotContain("test-only-private");
            if (failure instanceof GatewayException exception) {
                exception.headers().forEach((name, value) ->
                        assertThat(result.headers()).containsEntry(name, List.of(value)));
            }
        }
    }

    private static Stream<Arguments> terminalFailures() {
        return Stream.of(
                Arguments.of(new CompletionException(new HttpConnectTimeoutException("test-only-private")),
                        502, "BAD_GATEWAY"),
                Arguments.of(new CompletionException(new ConnectException("test-only-private")), 502, "BAD_GATEWAY"),
                Arguments.of(new CompletionException(new HttpTimeoutException("test-only-private")),
                        504, "GATEWAY_TIMEOUT"),
                Arguments.of(new CompletionException(new TimeoutException("test-only-private")),
                        504, "GATEWAY_TIMEOUT"),
                Arguments.of(new IllegalStateException("test-only-private"), 502, "BAD_GATEWAY"),
                Arguments.of(new GatewayException(GatewayErrorCode.FORBIDDEN, Map.of("X-Test-Error", "test-hint")),
                        403, "FORBIDDEN"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void terminalCancellationDoesNotBecomeAnErrorResponse(boolean synchronous) {
        FilterChain chain = new FilterChain(List.of(), context -> {
            if (synchronous) {
                throw new CancellationException();
            }
            return CompletableFuture.failedFuture(new CancellationException());
        }, new GatewayErrors(new ObjectMapper()));
        RequestContext context = context();

        assertThat(chain.execute(context).isCancelled()).isTrue();
        assertThat(context.errorCode()).isNull();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void nullFutureRemainsAnInternalContractError(boolean terminal) {
        FilterChain chain = new FilterChain(terminal ? List.of() : List.of((context, next) -> null),
                context -> null, new GatewayErrors(new ObjectMapper()));

        assertThat(chain.execute(context()).join().status()).isEqualTo(500);
    }

    @Test
    void filterThrowingAfterStartingNextCancelsPendingUpstream() {
        CompletableFuture<GatewayResponse> upstream = new CompletableFuture<>();
        GatewayFilter broken = (context, next) -> {
            next.next();
            throw new IllegalStateException("test-only-private");
        };
        FilterChain chain = new FilterChain(List.of(broken), context -> upstream,
                new GatewayErrors(new ObjectMapper()));

        assertThat(chain.execute(context()).join().status()).isEqualTo(500);
        assertThat(upstream.isCancelled()).isTrue();
    }

    @Test
    void repeatedNextIsAnInternalErrorEvenWhenSecondResultIsIgnored() {
        AtomicInteger calls = new AtomicInteger();
        GatewayFilter broken = (context, next) -> {
            CompletableFuture<GatewayResponse> first = next.next();
            next.next();
            return first;
        };
        FilterChain chain = new FilterChain(List.of(broken), context -> {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture(response(200));
        }, new GatewayErrors(new ObjectMapper()));
        assertThat(chain.execute(context()).join().status()).isEqualTo(500);
        assertThat(calls.get()).isEqualTo(1);
        assertThat(chain.execute(context()).join().status()).isEqualTo(500);
        assertThat(calls.get()).isEqualTo(2);
    }

    @Test
    void repeatedNextCancelsPendingUpstreamAndReturns500() {
        CompletableFuture<GatewayResponse> upstream = new CompletableFuture<>();
        GatewayFilter broken = (context, next) -> {
            CompletableFuture<GatewayResponse> first = next.next();
            next.next();
            return first;
        };
        FilterChain chain = new FilterChain(List.of(broken), context -> upstream, new GatewayErrors(new ObjectMapper()));
        assertThat(chain.execute(context()).join().status()).isEqualTo(500);
        assertThat(upstream.isCancelled()).isTrue();
    }

    @Test
    void cancellationCrossesDependentResponseStages() {
        CompletableFuture<GatewayResponse> upstream = new CompletableFuture<>();
        GatewayFilter postProcessing = (context, next) -> next.next().thenApply(response -> response);
        FilterChain chain = new FilterChain(List.of(new AccessLogFilter(), postProcessing), context -> upstream,
                new GatewayErrors(new ObjectMapper()));
        CompletableFuture<GatewayResponse> result = chain.execute(context());
        result.cancel(true);
        assertThat(upstream.isCancelled()).isTrue();
    }

    @Test
    void cancelledRequestCannotStartADeferredNextStep() {
        AtomicReference<GatewayFilter.Chain> deferred = new AtomicReference<>();
        AtomicInteger calls = new AtomicInteger();
        GatewayFilter wait = (context, next) -> {
            deferred.set(next);
            return new CompletableFuture<>();
        };
        FilterChain chain = new FilterChain(List.of(wait), context -> {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture(response(200));
        }, new GatewayErrors(new ObjectMapper()));
        chain.execute(context()).cancel(true);
        assertThat(deferred.get().next()).isCompletedExceptionally();
        assertThat(calls.get()).isZero();
    }

    private GatewayResponse response(int status) {
        return new GatewayResponse(status, Map.of(), new byte[0]);
    }

    private RequestContext context() {
        Route route = new Route("test", "/test", Set.of("GET"), URI.create("http://localhost"),
                0, AuthPolicy.NONE);
        return new RequestContext(new GatewayRequest("GET", URI.create("/test"), Map.of(),
                new byte[0], "127.0.0.1", "filter-test"), new GatewayConfigCompiler(Clock.systemUTC())
                .compile(new GatewayConfigCandidate(List.of(route), List.of()), 1));
    }
}
