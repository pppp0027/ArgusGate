package com.pppp.argusgate.core.filter;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pppp.argusgate.core.auth.ApiKeyAuthenticator;
import com.pppp.argusgate.core.auth.ApiKeyFilter;
import com.pppp.argusgate.core.error.GatewayErrorCode;
import com.pppp.argusgate.core.error.GatewayErrors;
import com.pppp.argusgate.core.request.GatewayRequest;
import com.pppp.argusgate.core.request.GatewayResponse;
import com.pppp.argusgate.core.request.RequestContext;
import com.pppp.argusgate.core.route.RouteFilter;
import com.pppp.argusgate.core.route.RouteTable;
import com.pppp.argusgate.model.auth.ApiKey;
import com.pppp.argusgate.model.route.AuthPolicy;
import com.pppp.argusgate.model.route.Route;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import static org.assertj.core.api.Assertions.assertThat;

class AccessLogFilterTest {

    private final Logger logger = (Logger) LoggerFactory.getLogger(AccessLogFilter.class);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
    private static final String TEST_KEY = "test-only-log-key";

    @BeforeEach
    void capture() {
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void detach() {
        logger.detachAppender(appender);
        appender.stop();
    }

    @Test
    void authenticatedUpstreamErrorIsLoggedOnceWithoutCredentialsOrGatewayErrorCode() throws Exception {
        RequestContext context = context(Map.of("X-API-Key", List.of(TEST_KEY),
                "Authorization", List.of("test-only-authorization")));
        assertThat(chain().execute(context).join().status()).isEqualTo(500);
        assertThat(appender.list).hasSize(1);
        String message = appender.list.get(0).getFormattedMessage();
        assertThat(message).contains("traceId=log-trace", "method=GET", "path=/api/echo", "routeId=demo",
                "status=500", "apiKeyId=test-id", "owner=test-owner", "errorCode=-", "authFailure=-")
                .containsPattern("durationMs=\\d+")
                .doesNotContain(TEST_KEY, hash(), "test-only-query", "test-only-body", "test-only-authorization");
    }

    @Test
    void authenticationAndProtocolRejectionsUseSameAccessLog() throws Exception {
        assertThat(chain().execute(context(Map.of())).join().status()).isEqualTo(401);
        RequestContext rejected = new RequestContext(context(Map.of()).request(), GatewayErrorCode.PAYLOAD_TOO_LARGE);
        assertThat(chain().execute(rejected).join().status()).isEqualTo(413);
        assertThat(appender.list).hasSize(2);
        assertThat(appender.list.get(0).getFormattedMessage())
                .contains("status=401", "errorCode=UNAUTHORIZED", "authFailure=missing", "routeId=demo");
        assertThat(appender.list.get(1).getFormattedMessage())
                .contains("status=413", "errorCode=PAYLOAD_TOO_LARGE", "routeId=-");
    }

    @Test
    void asynchronousFilterExceptionIsMappedBeforeLogging() {
        FilterChain chain = new FilterChain(List.of(new AccessLogFilter(), (context, next) ->
                CompletableFuture.failedFuture(new IllegalStateException("test-only-private-error"))),
                context -> CompletableFuture.completedFuture(new GatewayResponse(200, Map.of(), new byte[0])),
                new GatewayErrors(new ObjectMapper()));
        assertThat(chain.execute(context(Map.of())).join().status()).isEqualTo(500);
        assertThat(appender.list).hasSize(1);
        assertThat(appender.list.get(0).getFormattedMessage())
                .contains("status=500", "errorCode=INTERNAL_ERROR").doesNotContain("test-only-private-error");
    }

    @Test
    void shortCircuitResponseStillPassesThroughAccessLogAndGetsTraceId() {
        FilterChain chain = new FilterChain(List.of(new AccessLogFilter(), (context, next) ->
                CompletableFuture.completedFuture(new GatewayResponse(202, Map.of(), new byte[0]))),
                context -> {
                    throw new AssertionError("terminal must not run");
                }, new GatewayErrors(new ObjectMapper()));
        GatewayResponse response = chain.execute(context(Map.of())).join();
        assertThat(response.status()).isEqualTo(202);
        assertThat(response.headers()).containsEntry("X-Trace-Id", List.of("log-trace"));
        assertThat(appender.list).hasSize(1);
        assertThat(appender.list.get(0).getFormattedMessage()).contains("status=202", "routeId=-");
    }

    @Test
    void cancelledRequestStillLogsOnceAndCancelsUpstream() {
        CompletableFuture<GatewayResponse> upstream = new CompletableFuture<>();
        FilterChain chain = new FilterChain(List.of(new AccessLogFilter()), context -> upstream,
                new GatewayErrors(new ObjectMapper()));
        chain.execute(context(Map.of())).cancel(true);
        assertThat(upstream.isCancelled()).isTrue();
        assertThat(appender.list).hasSize(1);
        assertThat(appender.list.get(0).getFormattedMessage()).contains("status=499", "errorCode=-");
    }

    @Test
    void forbiddenFailureLogsOnlyCategoryWithoutIdentity() throws Exception {
        RequestContext context = context(Map.of("X-API-Key", List.of(TEST_KEY)));
        assertThat(chain("other").execute(context).join().status()).isEqualTo(403);
        assertThat(appender.list).hasSize(1);
        String message = appender.list.get(0).getFormattedMessage();
        assertThat(message).contains("status=403", "errorCode=FORBIDDEN", "authFailure=forbidden",
                "apiKeyId=-", "owner=-").doesNotContain(TEST_KEY, hash());
    }

    private FilterChain chain() throws Exception {
        return chain("demo");
    }

    private FilterChain chain(String allowedRoute) throws Exception {
        Route route = new Route("demo", "/api/**", Set.of("GET"), URI.create("http://localhost"), 1, AuthPolicy.API_KEY);
        ApiKey key = new ApiKey("test-id", "test-owner", hash(), ApiKey.Status.ACTIVE, null, Set.of(allowedRoute));
        return new FilterChain(List.of(new AccessLogFilter(), new RouteFilter(new RouteTable(List.of(route))),
                new ApiKeyFilter(new ApiKeyAuthenticator(List.of(key), Clock.systemUTC()))),
                context -> CompletableFuture.completedFuture(new GatewayResponse(500, Map.of(), new byte[0])),
                new GatewayErrors(new ObjectMapper()));
    }

    private RequestContext context(Map<String, List<String>> headers) {
        return new RequestContext(new GatewayRequest("GET", URI.create("/api/echo?secret=test-only-query"), headers,
                "test-only-body".getBytes(StandardCharsets.UTF_8), "127.0.0.1", "log-trace"));
    }

    private String hash() throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(TEST_KEY.getBytes(StandardCharsets.US_ASCII)));
    }
}
