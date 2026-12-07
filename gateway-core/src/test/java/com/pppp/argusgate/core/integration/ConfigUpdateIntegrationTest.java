package com.pppp.argusgate.core.integration;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pppp.argusgate.core.auth.ApiKeyFilter;
import com.pppp.argusgate.core.config.GatewayConfigStore;
import com.pppp.argusgate.core.config.GatewayProperties;
import com.pppp.argusgate.core.error.GatewayErrors;
import com.pppp.argusgate.core.filter.AccessLogFilter;
import com.pppp.argusgate.core.filter.GatewayFilter;
import com.pppp.argusgate.core.invoker.HttpHeaderPolicy;
import com.pppp.argusgate.core.invoker.HttpUpstreamInvoker;
import com.pppp.argusgate.core.lifecycle.GatewayLifecycleState;
import com.pppp.argusgate.core.lifecycle.InFlightRequests;
import com.pppp.argusgate.core.registry.ServiceDirectory;
import com.pppp.argusgate.core.request.GatewayRequestProcessor;
import com.pppp.argusgate.core.request.RequestContext;
import com.pppp.argusgate.core.route.RouteFilter;
import com.pppp.argusgate.core.server.NettyHttpServer;
import com.pppp.argusgate.core.support.GatewayTestProcessors;
import com.pppp.argusgate.model.auth.ApiKey;
import com.pppp.argusgate.model.config.GatewayConfigCandidate;
import com.pppp.argusgate.model.route.AuthPolicy;
import com.pppp.argusgate.model.route.Route;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

@Timeout(25)
class ConfigUpdateIntegrationTest {

    private static final String OLD_KEY = "test-only-api-key";
    private static final String NEW_KEY = "test-only-api-key-rotated";
    private static final String OLD_HASH = "84a3441a2ab0ae44267ee4a2d80df899b645f71fec8b5d50547946fa820946cc";
    private static final String NEW_HASH = "d03b302022e50ef68788f4d240f228d6c056baa5af9d869983cd8f27e52bc278";
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final AtomicInteger upstreamCalls = new AtomicInteger();
    private final AtomicReference<String> pauseAt = new AtomicReference<>();
    private final AtomicReference<RequestContext> pinned = new AtomicReference<>();
    private final CountDownLatch paused = new CountDownLatch(1);
    private final CompletableFuture<Void> resume = new CompletableFuture<>();
    private final AccessEvents logs = new AccessEvents();
    private final Logger accessLogger = (Logger) LoggerFactory.getLogger(AccessLogFilter.class);
    private HttpServer upstream;
    private NettyHttpServer gateway;
    private GatewayConfigStore store;

    @BeforeEach
    void startLocalServers() throws Exception {
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/", exchange -> {
            upstreamCalls.incrementAndGet();
            assertThat(exchange.getRequestHeaders().getFirst("X-API-Key")).isNull();
            byte[] body = (exchange.getRequestURI().getPath() + "|"
                    + exchange.getRequestHeaders().getFirst("X-Gateway-Api-Key-Id"))
                    .getBytes(StandardCharsets.UTF_8);
            try (exchange) {
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        upstream.start();
        store = new GatewayConfigStore(candidate("old", OLD_HASH, false), Clock.systemUTC());
        HttpUpstreamInvoker invoker = new HttpUpstreamInvoker(client, Duration.ofSeconds(5), new HttpHeaderPolicy());
        InFlightRequests inFlight = new InFlightRequests();
        GatewayRequestProcessor processor = GatewayTestProcessors.create(store, List.of(new AccessLogFilter(),
                gate("route"), new RouteFilter(), gate("auth"), new ApiKeyFilter(), gate("invoke")),
                invoker, Duration.ofSeconds(5), new GatewayErrors(new ObjectMapper()),
                new ServiceDirectory(), inFlight);
        GatewayProperties properties = new GatewayProperties();
        properties.getServer().setPort(0);
        gateway = new NettyHttpServer(properties, processor, inFlight, new GatewayLifecycleState());
        logs.start();
        accessLogger.addAppender(logs);
        gateway.start();
    }

    @AfterEach
    void stopLocalServers() {
        resume.complete(null);
        if (gateway != null) {
            gateway.stop();
        }
        if (upstream != null) {
            upstream.stop(0);
        }
        accessLogger.detachAppender(logs);
        logs.stop();
    }

    @Test
    void successfulUpdateChangesRoutesKeysAndPermissionsForNewRequests() throws Exception {
        assertResponse("/api/echo", OLD_KEY, "before", 200, "/old/echo|old", 1);
        var result = store.update(candidate("new", NEW_HASH, true));
        assertThat(result.oldVersion()).isEqualTo(1);
        assertThat(result.newVersion()).isEqualTo(2);
        assertThat(result.routeCount()).isEqualTo(2);
        assertThat(result.keyCount()).isEqualTo(1);
        assertResponse("/api/echo", NEW_KEY, "after", 200, "/new/echo|new", 2);
        assertResponse("/api/echo", OLD_KEY, "retired", 401, "UNAUTHORIZED", 2);
        assertResponse("/denied/echo", NEW_KEY, "denied", 403, "FORBIDDEN", 2);
        assertResponse("/api/echo", null, "missing", 401, "UNAUTHORIZED", 2);
        assertThat(upstreamCalls.get()).isEqualTo(2);
    }

    @Test
    void invalidUpdatePreservesOldRoutingAuthenticationAndVersion() throws Exception {
        var before = store.current();
        GatewayConfigCandidate invalid = new GatewayConfigCandidate(candidate("new", NEW_HASH, false).routes(),
                candidate("old", OLD_HASH, false).apiKeys());
        assertThatIllegalArgumentException().isThrownBy(() -> store.update(invalid))
                .withMessage("argusgate.api-keys[0].allowed-routes must reference existing route IDs");
        assertThat(store.current()).isSameAs(before);
        assertResponse("/api/echo", OLD_KEY, "still-old", 200, "/old/echo|old", 1);
        assertResponse("/api/echo", NEW_KEY, "not-active", 401, "UNAUTHORIZED", 1);
        assertThat(store.update(candidate("new", NEW_HASH, false)).newVersion()).isEqualTo(2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"route", "auth", "invoke"})
    void requestKeepsItsSnapshotAcrossUpdateAtEveryStage(String stage) throws Exception {
        pauseAt.set(stage);
        CompletableFuture<HttpResponse<String>> inFlight = client.sendAsync(
                request("/api/echo", OLD_KEY, "in-flight"), HttpResponse.BodyHandlers.ofString());
        assertThat(paused.await(5, TimeUnit.SECONDS)).isTrue();
        var original = pinned.get().snapshot();
        assertThat(original.version()).isEqualTo(1);
        store.update(candidate("new", NEW_HASH, false));
        assertThat(pinned.get().snapshot()).isSameAs(original);
        assertResponse("/api/echo", NEW_KEY, "new-request", 200, "/new/echo|new", 2);
        resume.complete(null);
        HttpResponse<String> old = inFlight.get(5, TimeUnit.SECONDS);
        assertThat(old.statusCode()).isEqualTo(200);
        assertThat(old.body()).isEqualTo("/old/echo|old");
        assertLog("in-flight", 1);
        assertResponse("/api/echo", OLD_KEY, "retired", 401, "UNAUTHORIZED", 2);
    }

    private GatewayFilter gate(String stage) {
        return (context, chain) -> {
            if (context.traceId().equals("in-flight") && stage.equals(pauseAt.get())) {
                pinned.set(context);
                paused.countDown();
                return resume.thenCompose(ignored -> chain.next());
            }
            return chain.next();
        };
    }

    private GatewayConfigCandidate candidate(String id, String hash, boolean includeDenied) {
        Route route = route(id, "/api/**", id);
        List<Route> routes = includeDenied ? List.of(route, route("denied", "/denied/**", "denied")) : List.of(route);
        return new GatewayConfigCandidate(routes,
                List.of(new ApiKey(id, "test-owner", hash, ApiKey.Status.ACTIVE, null, Set.of(id))));
    }

    private Route route(String id, String pattern, String upstreamPath) {
        return new Route(id, pattern, Set.of("GET"), URI.create("http://127.0.0.1:"
                + upstream.getAddress().getPort() + "/" + upstreamPath), 1, AuthPolicy.API_KEY);
    }

    private HttpRequest request(String path, String key, String traceId) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + gateway.port() + path))
                .timeout(Duration.ofSeconds(8)).header("X-Trace-Id", traceId);
        if (key != null) {
            builder.header("X-API-Key", key);
        }
        return builder.GET().build();
    }

    private void assertResponse(String path, String key, String traceId, int status, String body, long version) throws Exception {
        HttpResponse<String> response = client.send(request(path, key, traceId), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(response.body()).contains(body).doesNotContain("configVersion", OLD_HASH, NEW_HASH, OLD_KEY, NEW_KEY);
        assertThat(response.headers().firstValue("X-Config-Version")).isEmpty();
        assertLog(traceId, version);
    }

    private void assertLog(String traceId, long version) throws Exception {
        String log = logs.events.poll(5, TimeUnit.SECONDS);
        assertThat(log).isNotNull().contains("traceId=" + traceId + " ", "configVersion=" + version + " ")
                .doesNotContain(OLD_HASH, NEW_HASH, OLD_KEY, NEW_KEY);
    }

    private static final class AccessEvents extends AppenderBase<ILoggingEvent> {
        private final LinkedBlockingQueue<String> events = new LinkedBlockingQueue<>();

        @Override
        protected void append(ILoggingEvent event) {
            events.add(event.getFormattedMessage());
        }
    }
}
