package com.pppp.argusgate.core.integration;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.fasterxml.jackson.databind.ObjectMapper;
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
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.util.unit.DataSize;

import static org.assertj.core.api.Assertions.assertThat;

@Timeout(45)
class RequestSizeIntegrationTest {
    private static final int MIB = 1024 * 1024;
    private final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    private final GatewayProperties properties = new GatewayProperties();
    private final AtomicInteger calls = new AtomicInteger();
    private final java.util.concurrent.ExecutorService workers = Executors.newCachedThreadPool();
    private volatile CountDownLatch reached = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private GatewayConfigStore store;
    private NettyHttpServer gateway;
    private HttpServer upstream;

    @BeforeEach
    void start() throws Exception {
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.setExecutor(workers);
        upstream.createContext("/", this::upload);
        upstream.start();
        properties.getServer().setPort(0);
        properties.getServer().setLargeRequestBudget(DataSize.ofMegabytes(128));
        for (String name : List.of("upload", "default")) {
            var route = new GatewayProperties.RouteProperties();
            route.setRouteId(name);
            route.setPathPattern("/" + name + "/**");
            route.setAuthPolicy("NONE");
            route.setMethods(List.of("POST"));
            route.setUpstreamUri(URI.create("http://127.0.0.1:" + upstream.getAddress().getPort()));
            properties.getRoutes().add(route);
        }
        properties.getRoutes().get(0).setMaxRequestSizeBytes(22 * MIB);
        store = new GatewayConfigStore(properties.toCandidate(), Clock.systemUTC());
        var inFlight = new InFlightRequests();
        var timeout = Duration.ofSeconds(20);
        var invoker = new HttpUpstreamInvoker(client, timeout, new HttpHeaderPolicy());
        var processor = GatewayTestProcessors.create(store, List.of(new AccessLogFilter(), new RouteFilter()),
                invoker, timeout, new GatewayErrors(new ObjectMapper()), new ServiceDirectory(), inFlight);
        gateway = new NettyHttpServer(properties, processor, inFlight, new GatewayLifecycleState());
        gateway.start();
    }

    @AfterEach
    void stop() {
        release.countDown();
        gateway.stop();
        upstream.stop(0);
        workers.shutdownNow();
    }

    private void upload(HttpExchange exchange) throws IOException {
        try (exchange) {
            calls.incrementAndGet();
            var input = new java.io.BufferedInputStream(exchange.getRequestBody());
            // Controlled fixture uses one file and a fixed multipart envelope.
            long size = input.transferTo(java.io.OutputStream.nullOutputStream());
            reached.countDown();
            if (exchange.getRequestURI().getPath().endsWith("/hold")) {
                try {
                    release.await(15, TimeUnit.SECONDS);
                } catch (InterruptedException failure) {
                    Thread.currentThread().interrupt();
                }
            }
            String result = size > 20 * MIB ? "request exceeds 20 MiB"
                    : size > 10 * MIB + PREFIX.length + SUFFIX.length ? "file exceeds 10 MiB" : "ok";
            exchange.sendResponseHeaders(result.equals("ok") ? 200 : 413, result.length());
            exchange.getResponseBody().write(result.getBytes(StandardCharsets.US_ASCII));
        }
    }

    private static final byte[] PREFIX = ("--form\r\nContent-Disposition: form-data; name=\"file\"; "
            + "filename=\"demo.bin\"\r\nContent-Type: application/octet-stream\r\n\r\n")
            .getBytes(StandardCharsets.US_ASCII);
    private static final byte[] SUFFIX = "\r\n--form--\r\n".getBytes(StandardCharsets.US_ASCII);

    private HttpRequest post(String path, int bytes, boolean chunked) {
        byte[] payload = new byte[bytes];
        var file = chunked ? HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(payload))
                : HttpRequest.BodyPublishers.ofByteArray(payload);
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + gateway.port() + path))
                .header("Content-Type", "multipart/form-data; boundary=form")
                .expectContinue(true).timeout(Duration.ofSeconds(30))
                .POST(HttpRequest.BodyPublishers.concat(HttpRequest.BodyPublishers.ofByteArray(PREFIX),
                        file, HttpRequest.BodyPublishers.ofByteArray(SUFFIX))).build();
    }

    @Test
    void multipartHonorsRouteAndBusinessLimitsAndHotRollback() throws Exception {
        var reader = HttpResponse.BodyHandlers.ofString();
        assertThat(client.send(post("/upload", 10 * MIB, false), reader).statusCode()).isEqualTo(200);
        assertThat(client.send(post("/upload", 2 * MIB, true), reader).statusCode()).isEqualTo(200);
        var file = client.send(post("/upload", 10 * MIB + 1, false), reader);
        assertThat(file.statusCode()).isEqualTo(413);
        assertThat(file.body()).contains("file exceeds 10 MiB");
        assertThat(client.send(post("/upload", 20 * MIB, false), reader).body()).contains("request exceeds 20 MiB");
        assertThat(client.send(post("/upload", 22 * MIB, false), reader).body()).contains("PAYLOAD_TOO_LARGE");
        assertThat(client.send(post("/default", 2 * MIB, false), reader).statusCode()).isEqualTo(413);
        properties.getRoutes().get(0).setMaxRequestSizeBytes(null);
        store.update(properties.toCandidate());
        assertThat(client.send(post("/upload", 2 * MIB, false), reader).statusCode()).isEqualTo(413);
        assertThat(calls).hasValue(4);
    }

    @Test
    void oversizedChunkIsRejectedBeforeTerminator() throws Exception {
        properties.getRoutes().get(0).setMaxRequestSizeBytes(1024);
        store.update(properties.toCandidate());
        try (var socket = new Socket("127.0.0.1", gateway.port())) {
            socket.setSoTimeout(3000);
            var output = socket.getOutputStream();
            String headers = "POST /upload HTTP/1.1\r\nHost: test\r\nTransfer-Encoding: chunked\r\n\r\n";
            output.write((headers + "401\r\n" + "x".repeat(1025) + "\r\n").getBytes(StandardCharsets.US_ASCII));
            output.flush();
            String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
            assertThat(response).contains("413", "PAYLOAD_TOO_LARGE");
        }
        assertThat(calls).hasValue(0);
    }

    @Test
    void routeUpdateBetweenContinueAndBodyAppliesOnlyToNextRequest() throws Exception {
        try (var socket = new Socket("127.0.0.1", gateway.port())) {
            socket.setSoTimeout(5000);
            var output = socket.getOutputStream();
            String headers = "POST /upload HTTP/1.1\r\nHost: test\r\nContent-Length: 2097152\r\n"
                    + "Expect: 100-continue\r\nConnection: close\r\n\r\n";
            output.write(headers.getBytes(StandardCharsets.US_ASCII));
            var input = new java.io.BufferedReader(new java.io.InputStreamReader(
                    socket.getInputStream(), StandardCharsets.US_ASCII));
            assertThat(input.readLine()).contains("100 Continue");
            assertThat(input.readLine()).isEmpty();
            properties.getRoutes().remove(0);
            store.update(properties.toCandidate());
            output.write(new byte[2 * MIB]);
            assertThat(input.readLine()).contains("200 OK");
        }
        assertThat(client.send(post("/upload", 2 * MIB, false), HttpResponse.BodyHandlers.discarding())
                .statusCode()).isEqualTo(413);
    }

    @ParameterizedTest
    @ValueSource(ints = {4, 8, 16})
    void simultaneousChunkedUploadsStayWithinReservationBudget(int concurrency) throws Exception {
        int admitted = Math.min(concurrency, 128 / 22);
        reached = new CountDownLatch(admitted);
        var refused = new CountDownLatch(concurrency - admitted);
        var heapPeak = new AtomicLong();
        var directPeak = new AtomicLong();
        var memory = ManagementFactory.getMemoryMXBean();
        var direct = ManagementFactory.getPlatformMXBeans(java.lang.management.BufferPoolMXBean.class)
                .stream().filter(bean -> bean.getName().equals("direct")).findFirst().orElseThrow();
        var sampler = Executors.newSingleThreadScheduledExecutor();
        try {
            sampler.scheduleAtFixedRate(() -> {
                heapPeak.accumulateAndGet(memory.getHeapMemoryUsage().getUsed(), Math::max);
                directPeak.accumulateAndGet(direct.getMemoryUsed(), Math::max);
            }, 0, 10, TimeUnit.MILLISECONDS);
            var request = post("/upload/hold", 9 * MIB, true);
            var results = IntStream.range(0, concurrency)
                    .mapToObj(index -> client.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                            .thenApply(response -> {
                                if (response.statusCode() == 503) {
                                    refused.countDown();
                                }
                                return response.statusCode();
                            })).toList();
            assertThat(reached.await(8, TimeUnit.SECONDS)).isTrue();
            assertThat(refused.await(4, TimeUnit.SECONDS)).isTrue();
            assertThat(calls).hasValue(admitted);
            release.countDown();
            assertThat(results.stream().map(java.util.concurrent.CompletableFuture::join)
                    .filter(status -> status == 200).count()).isEqualTo(admitted);
            assertThat(client.send(post("/upload", 2 * MIB, true), HttpResponse.BodyHandlers.discarding())
                    .statusCode()).isEqualTo(200);
            System.out.printf("upload concurrency=%d admitted=%d heapPeakMiB=%d directPeakMiB=%d%n",
                    concurrency, admitted, heapPeak.get() / MIB, directPeak.get() / MIB);
        } finally {
            release.countDown();
            sampler.shutdownNow();
        }
    }
}
