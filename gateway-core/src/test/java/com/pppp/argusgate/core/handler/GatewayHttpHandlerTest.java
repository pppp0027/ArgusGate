package com.pppp.argusgate.core.handler;

import java.net.http.HttpClient;
import java.util.List;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pppp.argusgate.core.request.GatewayRequestProcessor;
import com.pppp.argusgate.core.error.GatewayErrors;
import com.pppp.argusgate.core.filter.AccessLogFilter;
import com.pppp.argusgate.core.route.RouteFilter;
import com.pppp.argusgate.core.invoker.HttpHeaderPolicy;
import com.pppp.argusgate.core.invoker.HttpUpstreamInvoker;
import com.pppp.argusgate.core.route.RouteTable;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.DecoderResult;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class GatewayHttpHandlerTest {

    private final GatewayRequestProcessor service = new GatewayRequestProcessor(
            List.of(new AccessLogFilter(), new RouteFilter(new RouteTable(List.of()))),
            new HttpUpstreamInvoker(HttpClient.newHttpClient(), java.time.Duration.ofSeconds(1), new HttpHeaderPolicy()),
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

    private DefaultFullHttpRequest request(HttpMethod method, String uri) {
        return new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, method, uri);
    }
}
