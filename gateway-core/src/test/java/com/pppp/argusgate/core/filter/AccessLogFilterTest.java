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
import com.pppp.argusgate.core.auth.ApiKeyFilter;
import com.pppp.argusgate.core.config.GatewayConfigCompiler;
import com.pppp.argusgate.core.config.GatewayConfigSnapshot;
import com.pppp.argusgate.core.error.GatewayErrorCode;
import com.pppp.argusgate.core.error.GatewayErrors;
import com.pppp.argusgate.core.error.GatewayException;
import com.pppp.argusgate.core.management.AccessLogBuffer;
import com.pppp.argusgate.core.management.AccessLogEntry;
import com.pppp.argusgate.core.ratelimit.RateLimitOutcome;
import com.pppp.argusgate.core.request.GatewayRequest;
import com.pppp.argusgate.core.request.GatewayResponse;
import com.pppp.argusgate.core.request.RequestContext;
import com.pppp.argusgate.core.stream.CancellationSource;
import com.pppp.argusgate.core.route.RouteFilter;
import com.pppp.argusgate.model.auth.ApiKey;
import com.pppp.argusgate.model.config.GatewayConfigCandidate;
import com.pppp.argusgate.model.route.AuthPolicy;
import com.pppp.argusgate.model.route.RateLimitDimension;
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
    private static final long CONFIG_VERSION = 7;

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
                "status=500", "apiKeyId=test-id", "owner=test-owner", "errorCode=-", "authFailure=-",
                "configVersion=7")
                .containsPattern("durationMs=\\d+")
                .doesNotContain(TEST_KEY, hash(), "test-only-query", "test-only-body", "test-only-authorization");
    }

    @Test
    void authenticationAndProtocolRejectionsUseSameAccessLog() throws Exception {
        assertThat(chain().execute(context(Map.of())).join().status()).isEqualTo(401);
        for (GatewayErrorCode rejection : List.of(GatewayErrorCode.BAD_REQUEST, GatewayErrorCode.PAYLOAD_TOO_LARGE)) {
            RequestContext rejected = new RequestContext(context(Map.of()).request(), rejection, snapshot("demo"));
            assertThat(chain().execute(rejected).join().status())
                    .isEqualTo(rejection == GatewayErrorCode.BAD_REQUEST ? 400 : 413);
        }
        assertThat(appender.list).hasSize(3);
        assertThat(appender.list.get(0).getFormattedMessage())
                .contains("status=401", "errorCode=UNAUTHORIZED", "authFailure=missing", "routeId=demo", "configVersion=7");
        assertThat(appender.list.get(1).getFormattedMessage())
                .contains("status=400", "errorCode=BAD_REQUEST", "routeId=-", "configVersion=7");
        assertThat(appender.list.get(2).getFormattedMessage())
                .contains("status=413", "errorCode=PAYLOAD_TOO_LARGE", "routeId=-", "configVersion=7");
    }

    @Test
    void asynchronousFilterExceptionIsMappedBeforeLogging() throws Exception {
        FilterChain chain = new FilterChain(List.of(new AccessLogFilter(), (context, next) ->
                CompletableFuture.failedFuture(new IllegalStateException("test-only-private-error"))),
                context -> CompletableFuture.completedFuture(new GatewayResponse(200, Map.of(), new byte[0])),
                new GatewayErrors(new ObjectMapper()));
        assertThat(chain.execute(context(Map.of())).join().status()).isEqualTo(500);
        assertThat(appender.list).hasSize(1);
        assertThat(appender.list.get(0).getFormattedMessage())
                .contains("status=500", "errorCode=INTERNAL_ERROR", "configVersion=7")
                .doesNotContain("test-only-private-error");
    }

    @Test
    void shortCircuitResponseStillPassesThroughAccessLogAndGetsTraceId() throws Exception {
        FilterChain chain = new FilterChain(List.of(new AccessLogFilter(), (context, next) ->
                CompletableFuture.completedFuture(new GatewayResponse(202, Map.of(), new byte[0]))),
                context -> {
                    throw new AssertionError("terminal must not run");
                }, new GatewayErrors(new ObjectMapper()));
        GatewayResponse response = chain.execute(context(Map.of())).join();
        assertThat(response.status()).isEqualTo(202);
        assertThat(response.headers()).containsEntry("X-Trace-Id", List.of("log-trace"));
        assertThat(appender.list).hasSize(1);
        assertThat(appender.list.get(0).getFormattedMessage()).contains("status=202", "routeId=-", "configVersion=7");
    }

    @Test
    void cancelledRequestStillLogsOnceAndCancelsUpstream() throws Exception {
        CompletableFuture<GatewayResponse> upstream = new CompletableFuture<>();
        FilterChain chain = new FilterChain(List.of(new AccessLogFilter()), context -> upstream,
                new GatewayErrors(new ObjectMapper()));
        chain.execute(context(Map.of())).cancel(true);
        assertThat(upstream.isCancelled()).isTrue();
        assertThat(appender.list).hasSize(1);
        assertThat(appender.list.get(0).getFormattedMessage())
                .contains("status=499", "errorCode=-", "outcome=cancelled", "configVersion=7");
    }

    @Test
    void cancelledRequestLogKeepsFirstCancellationSource() throws Exception {
        CompletableFuture<GatewayResponse> upstream = new CompletableFuture<>();
        FilterChain chain = new FilterChain(List.of(new AccessLogFilter()), context -> upstream,
                new GatewayErrors(new ObjectMapper()));
        RequestContext context = context(Map.of());
        synchronized (context) {
            context.claimCancel(CancellationSource.SHUTDOWN);
            context.claimCancel(CancellationSource.CLIENT_DISCONNECTED);
        }
        chain.execute(context).cancel(true);
        assertThat(upstream.isCancelled()).isTrue();
        assertThat(appender.list).hasSize(1);
        assertThat(appender.list.get(0).getFormattedMessage())
                .contains("status=499", "outcome=shutdown_cancelled");
    }

    @Test
    void forbiddenFailureLogsOnlyCategoryWithoutIdentity() throws Exception {
        RequestContext context = context(Map.of("X-API-Key", List.of(TEST_KEY)), "other");
        assertThat(chain().execute(context).join().status()).isEqualTo(403);
        assertThat(appender.list).hasSize(1);
        String message = appender.list.get(0).getFormattedMessage();
        assertThat(message).contains("status=403", "errorCode=FORBIDDEN", "authFailure=forbidden",
                "apiKeyId=-", "owner=-", "configVersion=7").doesNotContain(TEST_KEY, hash());
    }

    @Test
    void successfulResponseLogsSnapshotVersion() throws Exception {
        FilterChain chain = new FilterChain(List.of(new AccessLogFilter(), new RouteFilter(), new ApiKeyFilter()),
                context -> CompletableFuture.completedFuture(new GatewayResponse(200, Map.of(), new byte[0])),
                new GatewayErrors(new ObjectMapper()));
        assertThat(chain.execute(context(Map.of("X-API-Key", List.of(TEST_KEY)))).join().status()).isEqualTo(200);
        assertThat(appender.list).hasSize(1);
        assertThat(appender.list.get(0).getFormattedMessage())
                .contains("status=200", "routeId=demo", "apiKeyId=test-id", "configVersion=7");
    }

    @Test
    void grayFieldsShowCohortActualVersionAndFallbackWithoutSplitValues() throws Exception {
        RequestContext candidate = context(Map.of());
        candidate.grayCohort(com.pppp.argusgate.core.gray.GrayCohort.CANDIDATE);
        candidate.grayVersion("v2");
        logOnly(candidate, CompletableFuture.completedFuture(new GatewayResponse(200, Map.of(), new byte[0])));

        RequestContext fallback = context(Map.of());
        fallback.grayCohort(com.pppp.argusgate.core.gray.GrayCohort.CANDIDATE);
        fallback.grayVersion("v1");
        fallback.grayFallback(true);
        logOnly(fallback, CompletableFuture.completedFuture(new GatewayResponse(200, Map.of(), new byte[0])));

        assertThat(appender.list).hasSize(2);
        assertThat(appender.list.get(0).getFormattedMessage())
                .contains("grayCohort=candidate", "grayVersion=v2", "grayFallback=false");
        assertThat(appender.list.get(1).getFormattedMessage())
                .contains("grayCohort=candidate", "grayVersion=v1", "grayFallback=true");
    }

    @Test
    void rateLimitFieldsAreLowercaseSafeAndUseDashForUnknownOrDegradedValues() throws Exception {
        RequestContext allowed = context(Map.of());
        allowed.rateLimitOutcome(RateLimitOutcome.ALLOWED);
        allowed.rateLimitDimension(RateLimitDimension.OWNER);
        allowed.rateLimitRemaining(3L);
        logOnly(allowed, CompletableFuture.completedFuture(new GatewayResponse(200, Map.of(), new byte[0])));

        RequestContext rejected = context(Map.of());
        rejected.rateLimitOutcome(RateLimitOutcome.REJECTED);
        rejected.rateLimitDimension(RateLimitDimension.CLIENT_IP);
        rejected.rateLimitRemaining(0L);
        logOnly(rejected, CompletableFuture.completedFuture(new GatewayResponse(429, Map.of(), new byte[0])));

        RequestContext degraded = context(Map.of());
        degraded.rateLimitOutcome(RateLimitOutcome.DEGRADED);
        degraded.rateLimitDimension(RateLimitDimension.API_KEY);
        logOnly(degraded, CompletableFuture.failedFuture(
                new GatewayException(GatewayErrorCode.RATE_LIMIT_UNAVAILABLE)));

        assertThat(appender.list).hasSize(3);
        assertThat(appender.list.get(0).getFormattedMessage()).contains(
                "rateLimitOutcome=allowed", "rateLimitDimension=OWNER", "rateLimitRemaining=3");
        assertThat(appender.list.get(1).getFormattedMessage()).contains(
                "rateLimitOutcome=rejected", "rateLimitDimension=CLIENT_IP", "rateLimitRemaining=0");
        assertThat(appender.list.get(2).getFormattedMessage()).contains(
                "status=503", "errorCode=RATE_LIMIT_UNAVAILABLE", "rateLimitOutcome=degraded",
                "rateLimitDimension=API_KEY", "rateLimitRemaining=-");
        assertThat(String.join("\n", appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList()))
                .doesNotContain(TEST_KEY, hash(), "test-only-private-key", "argusgate:ratelimit:");
    }

    @Test
    void hostileRequestMetadataCannotForgeOrSplitTheAccessLogLine() throws Exception {
        String hostileRouteId = "demo\nforged=1";
        Route route = new Route(hostileRouteId, "/api/**", Set.of("GET"), URI.create("http://localhost"),
                1, AuthPolicy.API_KEY);
        ApiKey key = new ApiKey("test-id", "test-owner", hash(), ApiKey.Status.ACTIVE, null, Set.of(hostileRouteId));
        GatewayConfigSnapshot hostileSnapshot = new GatewayConfigCompiler(Clock.systemUTC())
                .compile(new GatewayConfigCandidate(List.of(route), List.of(key)), CONFIG_VERSION);
        RequestContext hostile = new RequestContext(new GatewayRequest("GET", URI.create("/api/echo"),
                Map.of("X-API-Key", List.of(TEST_KEY)), new byte[0], "127.0.0.1", "trace\r\nforged=1"),
                hostileSnapshot);
        hostile.upstreamService("service\rvalue");
        hostile.upstreamInstance("instance\tvalue");
        FilterChain chain = new FilterChain(List.of(new AccessLogFilter(), new RouteFilter(), new ApiKeyFilter()),
                context -> CompletableFuture.completedFuture(new GatewayResponse(200, Map.of(), new byte[0])),
                new GatewayErrors(new ObjectMapper()));

        assertThat(chain.execute(hostile).join().status()).isEqualTo(200);
        assertThat(appender.list).hasSize(1);
        String message = appender.list.get(0).getFormattedMessage();
        assertThat(message).doesNotContain("\n", "\r", "\t")
                .contains("traceId=trace__forged=1", "routeId=demo_forged=1",
                        "upstreamService=service_value", "upstreamInstance=instance_value",
                        "apiKeyId=test-id", "owner=test-owner")
                .doesNotContain(TEST_KEY, hash());
    }

    @Test
    void bufferReceivesRedactedEntryWithoutSensitiveFieldsAndPreservesSlf4jLine() throws Exception {
        AccessLogBuffer buffer = new AccessLogBuffer();
        FilterChain buffered = new FilterChain(List.of(new AccessLogFilter(buffer), new RouteFilter(), new ApiKeyFilter()),
                context -> CompletableFuture.completedFuture(new GatewayResponse(200, Map.of(), new byte[0])),
                new GatewayErrors(new ObjectMapper()));
        assertThat(buffered.execute(context(Map.of("X-API-Key", List.of(TEST_KEY)))).join().status()).isEqualTo(200);
        assertThat(appender.list).hasSize(1);
        assertThat(appender.list.get(0).getFormattedMessage())
                .contains("traceId=log-trace", "apiKeyId=test-id", "owner=test-owner");

        var page = buffer.query(new AccessLogBuffer.Query("log-trace", null, null, null, null, 1, 10));
        assertThat(page.items()).singleElement().satisfies((AccessLogEntry entry) -> {
            assertThat(entry.traceId()).isEqualTo("log-trace");
            assertThat(entry.routeId()).isEqualTo("demo");
            assertThat(entry.status()).isEqualTo("200");
            assertThat(entry.keyRef()).matches("[0-9a-f]{12}");
            assertThat(entry.toString())
                    .doesNotContain("test-id", "test-owner", TEST_KEY, hash(), "test-only-query", "test-only-body");
        });
    }

    private void logOnly(RequestContext context, CompletableFuture<GatewayResponse> terminal) {
        new FilterChain(List.of(new AccessLogFilter()), ignored -> terminal,
                new GatewayErrors(new ObjectMapper())).execute(context).join();
    }

    private FilterChain chain() {
        return new FilterChain(List.of(new AccessLogFilter(), new RouteFilter(), new ApiKeyFilter()),
                context -> CompletableFuture.completedFuture(new GatewayResponse(500, Map.of(), new byte[0])),
                new GatewayErrors(new ObjectMapper()));
    }

    private RequestContext context(Map<String, List<String>> headers) throws Exception {
        return context(headers, "demo");
    }

    private RequestContext context(Map<String, List<String>> headers, String allowedRoute) throws Exception {
        return new RequestContext(new GatewayRequest("GET", URI.create("/api/echo?secret=test-only-query"), headers,
                "test-only-body".getBytes(StandardCharsets.UTF_8), "127.0.0.1", "log-trace"), snapshot(allowedRoute));
    }

    private GatewayConfigSnapshot snapshot(String allowedRoute) throws Exception {
        Route route = new Route("demo", "/api/**", Set.of("GET"), URI.create("http://localhost"), 1, AuthPolicy.API_KEY);
        Route other = new Route("other", "/other/**", Set.of("GET"), URI.create("http://localhost"), 0, AuthPolicy.NONE);
        ApiKey key = new ApiKey("test-id", "test-owner", hash(), ApiKey.Status.ACTIVE, null, Set.of(allowedRoute));
        return new GatewayConfigCompiler(Clock.systemUTC())
                .compile(new GatewayConfigCandidate(List.of(route, other), List.of(key)), CONFIG_VERSION);
    }

    private String hash() throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(TEST_KEY.getBytes(StandardCharsets.US_ASCII)));
    }
}
