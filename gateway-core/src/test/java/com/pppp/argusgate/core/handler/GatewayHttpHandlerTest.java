package com.pppp.argusgate.core.handler;

import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pppp.argusgate.core.config.GatewayConfigStore;
import com.pppp.argusgate.core.error.GatewayErrorCode;
import com.pppp.argusgate.core.error.GatewayErrors;
import com.pppp.argusgate.core.filter.AccessLogFilter;
import com.pppp.argusgate.core.filter.GatewayFilter;
import com.pppp.argusgate.core.gray.GrayRoutingFilter;
import com.pppp.argusgate.core.invoker.HttpHeaderPolicy;
import com.pppp.argusgate.core.invoker.HttpUpstreamInvoker;
import com.pppp.argusgate.core.lifecycle.InFlightRequests;
import com.pppp.argusgate.core.observability.GatewayMetrics;
import com.pppp.argusgate.core.request.GatewayResponse;
import com.pppp.argusgate.core.request.GatewayRequestProcessor;
import com.pppp.argusgate.core.request.RequestContext;
import com.pppp.argusgate.core.route.RouteFilter;
import com.pppp.argusgate.core.support.GatewayTestProcessors;
import com.pppp.argusgate.model.config.GatewayConfigCandidate;
import com.pppp.argusgate.model.config.GatewayConfigCapabilities;
import com.pppp.argusgate.model.route.AuthPolicy;
import com.pppp.argusgate.model.route.GrayKey;
import com.pppp.argusgate.model.route.GrayPolicy;
import com.pppp.argusgate.model.route.Route;
import com.pppp.argusgate.model.route.UpstreamTarget;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.DecoderResult;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpRequestDecoder;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

import static org.assertj.core.api.Assertions.assertThat;

class GatewayHttpHandlerTest {

    private final GatewayRequestProcessor service = GatewayTestProcessors.create(
            new GatewayConfigStore(new GatewayConfigCandidate(List.of(new Route("known", "/known", Set.of("GET"),
                    URI.create("http://localhost"), 0, AuthPolicy.NONE)), List.of()), Clock.systemUTC()),
            List.of(new AccessLogFilter(), new RouteFilter()),
            new HttpUpstreamInvoker(HttpClient.newHttpClient(), java.time.Duration.ofSeconds(1), new HttpHeaderPolicy()),
            java.time.Duration.ofSeconds(1),
            new GatewayErrors(new ObjectMapper()));

    @Test
    void unknownRouteWritesJsonErrorWithGeneratedTraceId() {
        EmbeddedChannel channel = new EmbeddedChannel(new GatewayHttpHandler(service));
        channel.writeInbound(request(HttpMethod.GET, "/missing"));
        channel.runPendingTasks();
        FullHttpResponse response = channel.readOutbound();
        assertThat(response.status().code()).isEqualTo(404);
        assertThat(response.headers().get(HttpHeaderNames.CONTENT_TYPE)).startsWith("application/json");
        assertThat(response.headers().get("X-Trace-Id")).matches("[0-9a-f-]{36}");
        assertThat(response.content().toString(java.nio.charset.StandardCharsets.UTF_8))
                .contains("\"code\":\"ROUTE_NOT_FOUND\"", "\"message\":\"route not found\"");
        channel.finish();
    }

    @Test
    void invalidRequestFormatReturns400() {
        EmbeddedChannel channel = new EmbeddedChannel(new GatewayHttpHandler(service));
        DefaultFullHttpRequest request = request(HttpMethod.GET, "/missing");
        request.setDecoderResult(DecoderResult.failure(new IllegalArgumentException("malformed")));
        channel.writeInbound(request);
        channel.runPendingTasks();
        FullHttpResponse response = channel.readOutbound();
        assertThat(response.status().code()).isEqualTo(400);
        assertThat(response.content().toString(java.nio.charset.StandardCharsets.UTF_8)).contains("BAD_REQUEST");
        channel.finish();
    }

    @Test
    void grayHeadersUseOriginalUtf8OctetsAndNeverAppearInErrorsOrAccessLogs() {
        var gray = new GrayPolicy("v1", "v2", 10000, GrayKey.HEADER, "X-User-Id");
        var route = new Route("demo", "/demo", Set.of("GET"), new UpstreamTarget.Service("demo-provider", ""),
                0, AuthPolicy.NONE, null, null, gray);
        var store = new GatewayConfigStore(new GatewayConfigCandidate(List.of(route), List.of()),
                Clock.systemUTC(), new GatewayConfigCapabilities(true, false), null);
        var processor = GatewayTestProcessors.create(store,
                List.of(new AccessLogFilter(), new RouteFilter(), new GrayRoutingFilter(null)),
                new HttpUpstreamInvoker(HttpClient.newHttpClient(), java.time.Duration.ofSeconds(1),
                        new HttpHeaderPolicy()), java.time.Duration.ofSeconds(1), new GatewayErrors(new ObjectMapper()));
        var log = (Logger) LoggerFactory.getLogger(AccessLogFilter.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        log.addAppender(appender);
        var channel = new EmbeddedChannel(new HttpRequestDecoder(), new HttpObjectAggregator(8192),
                new GatewayHttpHandler(processor));
        try {
            String key = "private-" + "é".repeat(508);
            for (String value : List.of(key, key + "x")) {
                String raw = "GET /demo HTTP/1.1\r\nHost: localhost\r\nx-user-id: " + value + "\r\n\r\n";
                channel.writeInbound(Unpooled.copiedBuffer(raw, StandardCharsets.UTF_8));
                channel.runPendingTasks();
                FullHttpResponse response = channel.readOutbound();
                try {
                    assertThat(response.status().code()).isEqualTo(503);
                    assertThat(response.content().toString(StandardCharsets.UTF_8)).doesNotContain("private-");
                    assertThat(response.headers().toString()).doesNotContain("private-");
                } finally {
                    response.release();
                }
                String message = appender.list.get(appender.list.size() - 1).getFormattedMessage();
                assertThat(message).contains(value.equals(key) ? "grayCohort=candidate" : "grayCohort=baseline")
                        .contains("grayVersion=- grayFallback=false").doesNotContain("private-");
            }
        } finally {
            channel.finishAndReleaseAll();
            log.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void validTraceIdIsPassedThroughAndInvalidOneReplaced() {
        EmbeddedChannel first = new EmbeddedChannel(new GatewayHttpHandler(service));
        DefaultFullHttpRequest valid = request(HttpMethod.GET, "/missing");
        valid.headers().set("X-Trace-Id", "trace_ok-1");
        first.writeInbound(valid);
        first.runPendingTasks();
        assertThat(first.<FullHttpResponse>readOutbound().headers().get("X-Trace-Id")).isEqualTo("trace_ok-1");
        first.finish();

        EmbeddedChannel second = new EmbeddedChannel(new GatewayHttpHandler(service));
        DefaultFullHttpRequest invalid = request(HttpMethod.GET, "/missing");
        invalid.headers().set("X-Trace-Id", "bad trace!");
        second.writeInbound(invalid);
        second.runPendingTasks();
        assertThat(second.<FullHttpResponse>readOutbound().headers().get("X-Trace-Id"))
                .matches("[0-9a-f-]{36}").isNotEqualTo("bad trace!");
        second.finish();
    }

    @Test
    void headResponseHasNoBodyButKeepsContentLength() {
        EmbeddedChannel channel = new EmbeddedChannel(new GatewayHttpHandler(service));
        channel.writeInbound(request(HttpMethod.HEAD, "/missing"));
        channel.runPendingTasks();
        FullHttpResponse response = channel.readOutbound();
        assertThat(response.status().code()).isEqualTo(404);
        assertThat(response.content().readableBytes()).isZero();
        assertThat(response.headers().getInt(HttpHeaderNames.CONTENT_LENGTH)).isPositive();
        channel.finish();
    }

    @Test
    void connectionCloseIsHonoured() {
        EmbeddedChannel channel = new EmbeddedChannel(new GatewayHttpHandler(service));
        DefaultFullHttpRequest request = request(HttpMethod.GET, "/missing");
        HttpUtil.setKeepAlive(request, false);
        channel.writeInbound(request);
        channel.runPendingTasks();
        FullHttpResponse response = channel.readOutbound();
        assertThat(response.status().code()).isEqualTo(404);
        assertThat(response.headers().get(HttpHeaderNames.CONNECTION)).isEqualTo("close");
        channel.finish();
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 413})
    void nettyRejectionsKeepEntrySnapshotAndLogItsVersionAcrossUpdate(int status) {
        GatewayConfigCandidate candidate = new GatewayConfigCandidate(List.of(new Route("known", "/known",
                Set.of("GET"), URI.create("http://localhost"), 0, AuthPolicy.NONE)), List.of());
        GatewayConfigStore store = new GatewayConfigStore(candidate, Clock.systemUTC());
        CompletableFuture<Void> resume = new CompletableFuture<>();
        AtomicReference<RequestContext> pinned = new AtomicReference<>();
        GatewayRequestProcessor processor = GatewayTestProcessors.create(store,
                List.of(new AccessLogFilter(), (context, next) -> {
                    pinned.set(context);
                    return resume.thenCompose(ignored -> next.next());
                }, new RouteFilter()),
                new HttpUpstreamInvoker(HttpClient.newHttpClient(), java.time.Duration.ofSeconds(1), new HttpHeaderPolicy()),
                java.time.Duration.ofSeconds(1),
                new GatewayErrors(new ObjectMapper()));
        Logger logger = (Logger) LoggerFactory.getLogger(AccessLogFilter.class);
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        logger.addAppender(logs);
        EmbeddedChannel channel = new EmbeddedChannel(new GatewayHttpHandler(processor));
        try {
            if (status == 400) {
                DefaultFullHttpRequest malformed = request(HttpMethod.GET, "/known");
                malformed.setDecoderResult(DecoderResult.failure(new IllegalArgumentException("malformed")));
                channel.writeInbound(malformed);
                assertThat(malformed.refCnt()).isZero();
            } else {
                channel.pipeline().fireUserEventTriggered(new GatewayHttpHandler.RejectedRequest(
                        GatewayErrorCode.PAYLOAD_TOO_LARGE, "POST", "/known", "too-large"));
            }
            assertThat(pinned.get()).isNotNull();
            assertThat(pinned.get().snapshot().version()).isEqualTo(1);
            store.update(candidate);
            resume.complete(null);
            channel.runPendingTasks();
            FullHttpResponse response = channel.readOutbound();
            try {
                assertThat(response.status().code()).isEqualTo(status);
                assertThat(response.content().toString(java.nio.charset.StandardCharsets.UTF_8))
                        .doesNotContain("configVersion");
            } finally {
                response.release();
            }
            assertThat(logs.list).singleElement().satisfies(event -> assertThat(event.getFormattedMessage())
                    .contains("configVersion=1 ", "status=" + status + " "));
            assertThat(store.current().version()).isEqualTo(2);
        } finally {
            resume.complete(null);
            channel.finishAndReleaseAll();
            logger.detachAppender(logs);
            logs.stop();
        }
    }

    @Test
    void clientDisconnectCancelsInFlightRequestWithoutWritingHttpResponse() throws Exception {
        CompletableFuture<GatewayResponse> pending = new CompletableFuture<>();
        CountDownLatch entered = new CountDownLatch(1);
        InFlightRequests inFlight = new InFlightRequests();
        AtomicReference<String> status = new AtomicReference<>();
        AtomicReference<String> error = new AtomicReference<>();
        AtomicReference<String> outcome = new AtomicReference<>();
        GatewayMetrics metrics = new GatewayMetrics() {
            @Override
            public void request(String route, String method, String metricStatus, String errorCode,
                                String metricOutcome, String cohort, boolean fallback, long durationNanos) {
                status.set(metricStatus);
                error.set(errorCode);
                outcome.set(metricOutcome);
            }
        };
        GatewayConfigStore store = new GatewayConfigStore(new GatewayConfigCandidate(List.of(new Route("slow",
                "/slow", Set.of("GET"), URI.create("http://localhost"), 0, AuthPolicy.NONE)), List.of()),
                Clock.systemUTC());
        List<GatewayFilter> filters = List.of(new AccessLogFilter(), new RouteFilter());
        Function<RequestContext, CompletableFuture<GatewayResponse>> terminal = context -> {
            entered.countDown();
            return pending;
        };
        GatewayRequestProcessor processor = new GatewayRequestProcessor(store, filters, terminal,
                new GatewayErrors(new ObjectMapper()), inFlight, metrics);
        Logger logger = (Logger) LoggerFactory.getLogger(AccessLogFilter.class);
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        logger.addAppender(logs);
        EmbeddedChannel channel = new EmbeddedChannel(new GatewayHttpHandler(processor));
        try {
            channel.writeInbound(request(HttpMethod.GET, "/slow"));
            channel.runPendingTasks();
            assertThat(entered.await(1, TimeUnit.SECONDS)).isTrue();

            channel.close();
            channel.runPendingTasks();

            assertThat(pending).isCancelled();
            assertThat(channel.isActive()).isFalse();
            Object outbound = channel.readOutbound();
            assertThat(outbound).isNull();
            assertThat(inFlight.size()).isZero();
            assertThat(status.get()).isEqualTo("-");
            assertThat(error.get()).isEqualTo("CANCELLED");
            assertThat(outcome.get()).isEqualTo("client_disconnected");
            assertThat(logs.list).singleElement().satisfies(event -> assertThat(event.getFormattedMessage())
                    .contains("status=499", "errorCode=-", "outcome=client_disconnected"));
        } finally {
            channel.finishAndReleaseAll();
            logger.detachAppender(logs);
            logs.stop();
        }
    }

    private DefaultFullHttpRequest request(HttpMethod method, String uri) {
        return new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, method, uri);
    }
}
