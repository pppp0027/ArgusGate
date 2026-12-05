package com.pppp.argusgate.core.integration;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pppp.argusgate.core.config.GatewayProperties;
import com.pppp.argusgate.core.invoker.HttpForwardingService;
import com.pppp.argusgate.core.invoker.HttpHeaderPolicy;
import com.pppp.argusgate.core.invoker.HttpUpstreamInvoker;
import com.pppp.argusgate.core.route.RouteTable;
import com.pppp.argusgate.core.server.NettyHttpServer;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.util.unit.DataSize;

import static org.assertj.core.api.Assertions.assertThat;

class HttpForwardingIntegrationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static ExecutorService upstreamExecutor;
    private static HttpServer upstream;
    private static NettyHttpServer gateway;
    private static HttpClient client;
    private static int gatewayPort;

    @BeforeAll
    static void startStack() throws IOException {
        upstreamExecutor = Executors.newCachedThreadPool();
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.setExecutor(upstreamExecutor);
        upstream.createContext("/", HttpForwardingIntegrationTest::handleUpstream);
        upstream.start();
        int upstreamPort = upstream.getAddress().getPort();

        GatewayProperties properties = new GatewayProperties();
        properties.getServer().setPort(0);
        properties.getServer().setMaxRequestSize(DataSize.ofBytes(64));
        properties.getUpstream().setConnectTimeout(Duration.ofMillis(300));
        properties.getUpstream().setResponseTimeout(Duration.ofMillis(300));
        properties.getRoutes().add(route("demo", "/api/demo/**", List.of("GET", "POST"),
                "http://127.0.0.1:" + upstreamPort, 2));
        properties.getRoutes().add(route("slow", "/api/slow/**", List.of("GET"),
                "http://127.0.0.1:" + upstreamPort, 1));
        properties.getRoutes().add(route("down", "/api/down/**", List.of("GET"),
                "http://127.0.0.1:1", 2));

        HttpUpstreamInvoker invoker = new HttpUpstreamInvoker(HttpClient.newBuilder()
                .connectTimeout(properties.getUpstream().getConnectTimeout())
                .version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER).build(),
                properties.getUpstream().getResponseTimeout(), new HttpHeaderPolicy());
        gateway = new NettyHttpServer(properties,
                new HttpForwardingService(new RouteTable(properties.validatedRoutes()), invoker, MAPPER));
        gateway.start();
        gatewayPort = gateway.port();
        client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(2)).build();
    }

    @AfterAll
    static void stopStack() {
        if (gateway != null) {
            gateway.stop();
        }
        if (upstream != null) {
            upstream.stop(0);
        }
        if (upstreamExecutor != null) {
            upstreamExecutor.shutdownNow();
        }
    }

    @Test
    void getIsForwardedWithPathRewriteQueryAndForwardingHeaders() throws Exception {
        HttpResponse<String> response = send(HttpRequest.newBuilder(uri("/api/demo/echo/hello?name=argus&tag=a&tag=b"))
                .header("X-Trace-Id", "trace-ok_1")
                .header("X-Forwarded-For", "203.0.113.9")
                .header("X-Custom", "value-1")
                .GET().build());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("X-Trace-Id")).contains("trace-ok_1");
        assertThat(response.headers().firstValue("X-Upstream")).contains("yes");
        JsonNode echo = MAPPER.readTree(response.body());
        assertThat(echo.get("method").asText()).isEqualTo("GET");
        assertThat(echo.get("path").asText()).isEqualTo("/echo/hello");
        assertThat(echo.get("query").asText()).isEqualTo("name=argus&tag=a&tag=b");
        assertThat(echo.get("traceId").asText()).isEqualTo("trace-ok_1");
        assertThat(echo.get("forwardedFor").asText()).isEqualTo("203.0.113.9, 127.0.0.1");
        assertThat(echo.get("forwardedHost").asText()).contains("127.0.0.1");
        assertThat(echo.get("forwardedProto").asText()).isEqualTo("http");
    }

    @Test
    void postBodyAndContentTypeAreForwarded() throws Exception {
        String body = "{\"message\":\"hello\"}";
        HttpResponse<String> response = send(HttpRequest.newBuilder(uri("/api/demo/echo"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build());
        assertThat(response.statusCode()).isEqualTo(200);
        JsonNode echo = MAPPER.readTree(response.body());
        assertThat(echo.get("method").asText()).isEqualTo("POST");
        assertThat(echo.get("path").asText()).isEqualTo("/echo");
        assertThat(echo.get("body").asText()).isEqualTo(body);
        assertThat(echo.get("contentType").asText()).isEqualTo("application/json");
    }

    @Test
    void traceIdIsGeneratedOrReplacedWhenAbsentOrInvalid() throws Exception {
        HttpResponse<String> generated = send(HttpRequest.newBuilder(uri("/api/demo/echo"))
                .header("X-Trace-Id", "bad trace!").GET().build());
        String replaced = generated.headers().firstValue("X-Trace-Id").orElseThrow();
        assertThat(replaced).matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
                .isNotEqualTo("bad trace!");
        assertThat(MAPPER.readTree(generated.body()).get("traceId").asText()).isEqualTo(replaced);

        HttpResponse<String> absent = send(HttpRequest.newBuilder(uri("/api/demo/echo")).GET().build());
        assertThat(absent.headers().firstValue("X-Trace-Id").orElseThrow())
                .matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    }

    @Test
    void unknownRouteReturnsJson404() throws Exception {
        HttpResponse<String> response = send(HttpRequest.newBuilder(uri("/not-found")).GET().build());
        assertThat(response.statusCode()).isEqualTo(404);
        JsonNode error = MAPPER.readTree(response.body());
        assertThat(error.get("code").asText()).isEqualTo("ROUTE_NOT_FOUND");
        assertThat(error.get("traceId").asText())
                .isEqualTo(response.headers().firstValue("X-Trace-Id").orElseThrow());
    }

    @Test
    void unsupportedMethodReturns405WithAllow() throws Exception {
        HttpResponse<String> response = send(HttpRequest.newBuilder(uri("/api/demo/echo"))
                .method("PUT", HttpRequest.BodyPublishers.noBody()).build());
        assertThat(response.statusCode()).isEqualTo(405);
        assertThat(response.headers().firstValue("Allow")).contains("GET, POST");
        assertThat(MAPPER.readTree(response.body()).get("code").asText()).isEqualTo("METHOD_NOT_ALLOWED");
    }

    @Test
    void oversizedBodyReturnsJson413() throws Exception {
        HttpResponse<String> response = send(HttpRequest.newBuilder(uri("/api/demo/echo"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("x".repeat(200))).build());
        assertThat(response.statusCode()).isEqualTo(413);
        assertThat(MAPPER.readTree(response.body()).get("code").asText()).isEqualTo("PAYLOAD_TOO_LARGE");
    }

    @Test
    void unreachableUpstreamReturns502() throws Exception {
        HttpResponse<String> response = send(HttpRequest.newBuilder(uri("/api/down/echo")).GET().build());
        assertThat(response.statusCode()).isEqualTo(502);
        assertThat(MAPPER.readTree(response.body()).get("code").asText()).isEqualTo("BAD_GATEWAY");
    }

    @Test
    void upstreamTimeoutReturns504() throws Exception {
        HttpResponse<String> response = send(HttpRequest.newBuilder(uri("/api/slow/echo"))
                .timeout(Duration.ofSeconds(2)).GET().build());
        assertThat(response.statusCode()).isEqualTo(504);
        assertThat(MAPPER.readTree(response.body()).get("code").asText()).isEqualTo("GATEWAY_TIMEOUT");
    }

    @Test
    void downstreamStatusAndBodyArePassedThrough() throws Exception {
        HttpResponse<String> response = send(HttpRequest.newBuilder(uri("/api/demo/status/418")).GET().build());
        assertThat(response.statusCode()).isEqualTo(418);
        assertThat(response.body()).isEqualTo("teapot");
        assertThat(response.headers().firstValue("X-Upstream")).contains("yes");
    }

    @Test
    void sequentialRequestsOnOneClientSucceed() throws Exception {
        for (int index = 0; index < 3; index++) {
            HttpResponse<String> response = send(HttpRequest.newBuilder(uri("/api/demo/echo/" + index)).GET().build());
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(MAPPER.readTree(response.body()).get("path").asText()).isEqualTo("/echo/" + index);
        }
    }

    private HttpResponse<String> send(HttpRequest request) throws IOException, InterruptedException {
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static URI uri(String path) {
        return URI.create("http://127.0.0.1:" + gatewayPort + path);
    }

    private static GatewayProperties.RouteProperties route(String id, String pattern,
                                                           List<String> methods, String upstream, int strip) {
        GatewayProperties.RouteProperties route = new GatewayProperties.RouteProperties();
        route.setRouteId(id);
        route.setPathPattern(pattern);
        route.setMethods(methods);
        route.setUpstreamUri(URI.create(upstream));
        route.setStripPrefix(strip);
        return route;
    }

    private static void handleUpstream(HttpExchange exchange) throws IOException {
        try {
            String path = exchange.getRequestURI().getRawPath();
            byte[] requestBody = exchange.getRequestBody().readAllBytes();
            if (path.startsWith("/slow")) {
                try {
                    Thread.sleep(900);
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                }
            }
            if (path.endsWith("/status/418")) {
                byte[] body = "teapot".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("X-Upstream", "yes");
                exchange.sendResponseHeaders(418, body.length);
                exchange.getResponseBody().write(body);
                return;
            }
            Map<String, Object> echo = new LinkedHashMap<>();
            echo.put("method", exchange.getRequestMethod());
            echo.put("path", path);
            echo.put("query", exchange.getRequestURI().getRawQuery());
            echo.put("body", new String(requestBody, StandardCharsets.UTF_8));
            echo.put("traceId", exchange.getRequestHeaders().getFirst("X-Trace-Id"));
            echo.put("forwardedFor", exchange.getRequestHeaders().getFirst("X-Forwarded-For"));
            echo.put("forwardedHost", exchange.getRequestHeaders().getFirst("X-Forwarded-Host"));
            echo.put("forwardedProto", exchange.getRequestHeaders().getFirst("X-Forwarded-Proto"));
            echo.put("contentType", exchange.getRequestHeaders().getFirst("Content-Type"));
            byte[] body = MAPPER.writeValueAsBytes(echo);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.getResponseHeaders().add("X-Upstream", "yes");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
        } finally {
            exchange.close();
        }
    }
}
