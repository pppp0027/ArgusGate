package com.pppp.argusgate.core.integration;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pppp.argusgate.core.auth.ApiKeyFilter;
import com.pppp.argusgate.core.config.GatewayConfigStore;
import com.pppp.argusgate.core.config.GatewayProperties;
import com.pppp.argusgate.core.error.GatewayErrors;
import com.pppp.argusgate.core.filter.AccessLogFilter;
import com.pppp.argusgate.core.invoker.HttpHeaderPolicy;
import com.pppp.argusgate.core.invoker.HttpUpstreamInvoker;
import com.pppp.argusgate.core.lifecycle.GatewayLifecycleState;
import com.pppp.argusgate.core.lifecycle.InFlightRequests;
import com.pppp.argusgate.core.registry.ServiceDirectory;
import com.pppp.argusgate.core.route.RouteFilter;
import com.pppp.argusgate.core.server.NettyHttpServer;
import com.pppp.argusgate.core.support.GatewayTestProcessors;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HttpSseForwardingIntegrationTest {
    private static final byte[] FIRST = ": ping\r\nevent: answer\r\ndata:  你好  \r\n\r\n".getBytes(StandardCharsets.UTF_8);
    private static final byte[] LAST = "event: end\ndata: done\n\n".getBytes(StandardCharsets.UTF_8);
    private static NettyHttpServer gateway;
    private static HttpServer upstream;
    private static HttpClient client;
    private static volatile HttpHandler handler;

    @BeforeAll
    static void start() throws Exception {
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/", exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().set("Content-Type", "Text/Event-Stream; charset=utf-8");
                handler.handle(exchange);
            }
        });
        upstream.start();
        client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        var properties = new GatewayProperties();
        properties.getServer().setPort(0);
        var route = new GatewayProperties.RouteProperties();
        route.setRouteId("events");
        route.setPathPattern("/**");
        route.setMethods(List.of("GET"));
        route.setUpstreamUri(URI.create("http://127.0.0.1:" + upstream.getAddress().getPort()));
        route.setAuthPolicy("NONE");
        properties.getRoutes().add(route);
        var store = new GatewayConfigStore(properties.toCandidate(), Clock.systemUTC());
        var timeout = Duration.ofSeconds(6);
        var invoker = new HttpUpstreamInvoker(client, timeout, new HttpHeaderPolicy());
        var inFlight = new InFlightRequests();
        gateway = new NettyHttpServer(properties, GatewayTestProcessors.create(store,
                List.of(new AccessLogFilter(), new RouteFilter(), new ApiKeyFilter()), invoker,
                timeout, new GatewayErrors(new ObjectMapper()), new ServiceDirectory(), inFlight),
                inFlight, new GatewayLifecycleState());
        gateway.start();
    }

    @AfterAll
    static void stop() {
        if (gateway != null) {
            gateway.stop();
        }
        upstream.stop(0);
    }

    private HttpRequest request() {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + gateway.port() + "/events"))
                .timeout(Duration.ofSeconds(8)).build();
    }

    @Test
    void clientReceivesFirstChunkBeforeUpstreamIsReleased() throws Exception {
        var flushed = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        handler = exchange -> {
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().write(FIRST);
            exchange.getResponseBody().flush();
            flushed.countDown();
            try {
                if (release.await(5, TimeUnit.SECONDS)) {
                    exchange.getResponseBody().write(LAST);
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        };
        var response = client.sendAsync(request(), HttpResponse.BodyHandlers.ofInputStream());
        var first = response.thenApplyAsync(value -> {
            try {
                return value.body().readNBytes(FIRST.length);
            } catch (IOException failure) {
                throw new java.io.UncheckedIOException(failure);
            }
        });
        try {
            assertThat(flushed.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(first).as("first SSE bytes while upstream is paused")
                    .succeedsWithin(Duration.ofSeconds(2)).isEqualTo(FIRST);
        } finally {
            release.countDown();
        }
        try (var body = response.join().body()) {
            assertThat(body.readAllBytes()).isEqualTo(LAST);
        }
    }

    @Test
    void downstreamDisconnectClosesUpstream() throws Exception {
        var closed = new CountDownLatch(1);
        handler = exchange -> {
            exchange.sendResponseHeaders(200, 0);
            try {
                var output = exchange.getResponseBody();
                output.write(FIRST);
                output.flush();
                byte[] block = new byte[8192];
                for (int i = 0; i < 8192; i++) {
                    output.write(block);
                    output.flush();
                }
            } catch (IOException disconnected) {
                closed.countDown();
            }
        };
        try (var body = client.send(request(), HttpResponse.BodyHandlers.ofInputStream()).body()) {
            assertThat(body.readNBytes(FIRST.length)).isEqualTo(FIRST);
        }
        assertThat(closed.await(4, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void truncatedBeforeFirstByteReturnsGatewayError() throws Exception {
        handler = exchange -> exchange.sendResponseHeaders(200, 100);
        var response = client.send(request(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(502);
        assertThat(response.body()).contains("BAD_GATEWAY");
    }

    @Test
    void truncatedAfterFirstByteAbortsWithoutJsonOrRetry() throws Exception {
        var calls = new AtomicInteger();
        handler = exchange -> {
            calls.incrementAndGet();
            exchange.sendResponseHeaders(202, FIRST.length + 100);
            exchange.getResponseBody().write(FIRST);
            exchange.getResponseBody().flush();
        };
        var response = client.send(request(), HttpResponse.BodyHandlers.ofInputStream());
        assertThat(response.statusCode()).isEqualTo(202);
        try (var body = response.body()) {
            assertThat(body.readNBytes(FIRST.length)).isEqualTo(FIRST);
            assertThatThrownBy(body::read).isInstanceOf(IOException.class);
        }
        assertThat(calls).hasValue(1);
    }

    @Test
    void downloadRetainsBinaryBytesQueryAndDisposition() throws Exception {
        byte[] binary = {0, -1, 10, 13, -128, 64};
        handler = exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "application/octet-stream");
            exchange.getResponseHeaders().set("Content-Disposition", "attachment; filename=test.bin");
            exchange.sendResponseHeaders("file=a%20b".equals(exchange.getRequestURI().getRawQuery()) ? 200 : 400,
                    binary.length);
            exchange.getResponseBody().write(binary);
        };
        var download = HttpRequest.newBuilder(URI.create(request().uri() + "?file=a%20b")).build();
        var result = client.send(download, HttpResponse.BodyHandlers.ofByteArray());
        assertThat(result.statusCode()).isEqualTo(200);
        assertThat(result.headers().firstValue("Content-Disposition")).contains("attachment; filename=test.bin");
        assertThat(result.body()).isEqualTo(binary);
    }
}
