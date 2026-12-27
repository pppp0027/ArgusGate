package com.pppp.argusgate.core.integration;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Clock;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pppp.argusgate.core.config.GatewayProperties;
import com.pppp.argusgate.core.lifecycle.GatewayLifecycleState;
import com.pppp.argusgate.core.lifecycle.InFlightRequests;
import com.pppp.argusgate.core.registry.ServiceDirectory;
import com.pppp.argusgate.core.support.GatewayTestProcessors;
import com.pppp.argusgate.core.config.GatewayConfigStore;
import com.pppp.argusgate.model.config.GatewayConfigCandidate;
import com.pppp.argusgate.core.auth.ApiKeyFilter;
import com.pppp.argusgate.core.error.GatewayErrors;
import com.pppp.argusgate.core.filter.AccessLogFilter;
import com.pppp.argusgate.core.route.RouteFilter;
import com.pppp.argusgate.model.auth.ApiKey;
import com.pppp.argusgate.core.invoker.HttpHeaderPolicy;
import com.pppp.argusgate.core.invoker.HttpUpstreamInvoker;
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
    private static final String TEST_KEY = "test-only-demo-key";
    private static final AtomicInteger UPSTREAM_REQUESTS = new AtomicInteger();
    private static ExecutorService upstreamExecutor;
    private static HttpServer upstream;
    private static NettyHttpServer gateway;
    private static HttpClient client;
    private static int gatewayPort;

    @BeforeAll
    static void startStack() throws Exception {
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
        properties.getRoutes().get(0).setAuthPolicy("API_KEY");
        properties.getRoutes().add(route("public", "/api/public/**", List.of("GET"),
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
        GatewayConfigStore store = new GatewayConfigStore(new GatewayConfigCandidate(properties.toCandidate().routes(), List.of(
                key("test-demo", TEST_KEY, ApiKey.Status.ACTIVE, null, "demo"),
                key("test-limited", "test-only-limited-key", ApiKey.Status.ACTIVE, null, "public"),
                key("test-disabled", "test-only-disabled-key", ApiKey.Status.DISABLED, null, "demo"),
                key("test-expired", "test-only-expired-key", ApiKey.Status.ACTIVE,
                        java.time.Instant.EPOCH, "demo"))), Clock.systemUTC());
        InFlightRequests inFlight = new InFlightRequests();
        gateway = new NettyHttpServer(properties, GatewayTestProcessors.create(store,
                List.of(new AccessLogFilter(), new RouteFilter(), new ApiKeyFilter()), invoker,
                properties.getUpstream().getResponseTimeout(), new GatewayErrors(MAPPER),
                new ServiceDirectory(), inFlight), inFlight, new GatewayLifecycleState());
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
        assertThat(echo.get("forwardedFor").asText()).isEqualTo("127.0.0.1");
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

    @Test
    void missingKeyReturns401WithoutCallingUpstream() throws Exception {
        int before = UPSTREAM_REQUESTS.get();
        HttpResponse<String> response = client.send(HttpRequest.newBuilder(uri("/api/demo/echo"))
                .header("X-Trace-Id", "auth-missing").GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(response.headers().firstValue("WWW-Authenticate")).contains("ApiKey realm=\"ArgusGate\"");
        assertThat(MAPPER.readTree(response.body()).get("code").asText()).isEqualTo("UNAUTHORIZED");
        assertThat(MAPPER.readTree(response.body()).get("traceId").asText()).isEqualTo("auth-missing");
        assertThat(UPSTREAM_REQUESTS.get()).isEqualTo(before);
    }

    @Test
    void invalidDisabledAndExpiredKeysReturnSame401WithoutCallingUpstream() throws Exception {
        int before = UPSTREAM_REQUESTS.get();
        String expectedBody = null;
        for (String key : List.of("test-only-wrong-key", "test-only-disabled-key", "test-only-expired-key")) {
            HttpResponse<String> response = client.send(HttpRequest.newBuilder(uri("/api/demo/echo"))
                    .header("X-API-Key", key).header("X-Trace-Id", "auth-rejected").GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(401);
            assertThat(response.headers().firstValue("WWW-Authenticate")).contains("ApiKey realm=\"ArgusGate\"");
            if (expectedBody == null) {
                expectedBody = response.body();
            }
            assertThat(response.body()).isEqualTo(expectedBody).doesNotContain(key, "disabled", "expired");
        }
        assertThat(UPSTREAM_REQUESTS.get()).isEqualTo(before);
    }

    @Test
    void validKeyWithoutRoutePermissionReturns403WithoutCallingUpstream() throws Exception {
        int before = UPSTREAM_REQUESTS.get();
        HttpResponse<String> response = client.send(HttpRequest.newBuilder(uri("/api/demo/echo"))
                .header("X-API-Key", "test-only-limited-key").GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(403);
        JsonNode forbidden = MAPPER.readTree(response.body());
        assertThat(forbidden.get("code").asText()).isEqualTo("FORBIDDEN");
        assertThat(forbidden.get("traceId").asText())
                .isEqualTo(response.headers().firstValue("X-Trace-Id").orElseThrow());
        assertThat(response.headers().firstValue("WWW-Authenticate")).isEmpty();
        assertThat(UPSTREAM_REQUESTS.get()).isEqualTo(before);
    }

    @Test
    void identityHeadersAreTrustedAndOriginalKeyIsNotForwarded() throws Exception {
        int before = UPSTREAM_REQUESTS.get();
        HttpResponse<String> response = send(HttpRequest.newBuilder(uri("/api/demo/echo"))
                .header("X-Gateway-Api-Key-Id", "forged-key")
                .header("X-Gateway-Owner", "forged-owner").GET().build());
        assertThat(response.statusCode()).isEqualTo(200);
        JsonNode echo = MAPPER.readTree(response.body());
        assertThat(echo.get("apiKeyId").asText()).isEqualTo("test-demo");
        assertThat(echo.get("owner").asText()).isEqualTo("test-owner");
        assertThat(echo.get("apiKey").isNull()).isTrue();
        assertThat(response.body()).doesNotContain(TEST_KEY, "forged-key", "forged-owner");
        assertThat(UPSTREAM_REQUESTS.get()).isEqualTo(before + 1);
    }

    @Test
    void publicRouteNeedsNoKeyAndStripsAllClientIdentityHeaders() throws Exception {
        for (boolean supplyKey : List.of(false, true)) {
            HttpRequest.Builder request = HttpRequest.newBuilder(uri("/api/public/echo"))
                    .header("X-Gateway-Api-Key-Id", "forged-key").header("X-Gateway-Owner", "forged-owner");
            if (supplyKey) {
                request.header("X-API-Key", TEST_KEY);
            }
            HttpResponse<String> response = client.send(request.GET().build(), HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(200);
            JsonNode echo = MAPPER.readTree(response.body());
            assertThat(echo.get("apiKeyId").isNull()).isTrue();
            assertThat(echo.get("owner").isNull()).isTrue();
            assertThat(echo.get("apiKey").isNull()).isTrue();
        }
    }

    @Test
    void upstreamReceivesOnlyCanonicalIdentityAndBusinessAuthorization() throws Exception {
        var request = HttpRequest.newBuilder(uri("/api/public/identity"))
                .header("Authorization", "business-session-marker")
                .header("X-Trace-Id", "valid-trace").header("x-trace-id", "other-trace")
                .header("x-USER-id", "duplicate");
        for (String name : List.of("X-User-Id", "X-User-Uuid", "X-Team-Id", "X-Team-Role", "X-Role",
                "X-Roles", "X-Admin", "X-Internal-Service-Token", "X-Internal-Contract-Version",
                "X-Caller-User-Id", "X-Caller-User-Uuid", "X-Caller-Admin", "X-Remaining-Budget-Ms",
                "X-Operation-Id", "X-Gateway-Owner", "X-Gateway-Api-Key-Id", "X-Gateway-Route-Id",
                "X-Route-Id", "Proxy-Client-IP", "WL-Proxy-Client-IP", "HTTP_CLIENT_IP", "X-Real-IP")) {
            request.header(name, "untrusted");
        }
        var response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        JsonNode echo = MAPPER.readTree(response.body());
        assertThat(echo.get("forged").asBoolean()).isFalse();
        assertThat(echo.get("businessAuthorization").asBoolean()).isTrue();
        assertThat(echo.get("route").asText()).isEqualTo("public");
        assertThat(echo.get("traces").size()).isOne();
        assertThat(echo.get("traces").get(0).asText()).isEqualTo(response.headers().firstValue("X-Trace-Id").orElseThrow());
    }

    @Test
    void duplicateKeyHeadersAreRejectedBeforeUpstream() throws Exception {
        int before = UPSTREAM_REQUESTS.get();
        HttpResponse<String> response = client.send(HttpRequest.newBuilder(uri("/api/demo/echo"))
                .header("X-API-Key", TEST_KEY).header("X-API-Key", TEST_KEY).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(UPSTREAM_REQUESTS.get()).isEqualTo(before);
    }

    @Test
    void routingErrorsPrecedeAuthenticationWhenNoKeyIsPresent() throws Exception {
        for (String path : List.of("/not-found", "/api/demo/echo")) {
            HttpResponse<String> response = client.send(HttpRequest.newBuilder(uri(path))
                    .method("DELETE", HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(path.equals("/not-found") ? 404 : 405);
        }
    }

    private static ApiKey key(String id, String plaintext, ApiKey.Status status,
                              java.time.Instant expiresAt, String route) throws Exception {
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(plaintext.getBytes(StandardCharsets.US_ASCII)));
        return new ApiKey(id, "test-owner", hash, status, expiresAt, Set.of(route));
    }

    private HttpResponse<String> send(HttpRequest request) throws IOException, InterruptedException {
        return client.send(HttpRequest.newBuilder(request, (name, value) -> true)
                .setHeader("X-API-Key", TEST_KEY).build(), HttpResponse.BodyHandlers.ofString());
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
        route.setAuthPolicy("NONE");
        return route;
    }

    private static void handleUpstream(HttpExchange exchange) throws IOException {
        try {
            UPSTREAM_REQUESTS.incrementAndGet();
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
            if (path.equals("/identity")) {
                var headers = exchange.getRequestHeaders();
                echo.put("forged", headers.values().stream().flatMap(List::stream)
                        .anyMatch(value -> value.equals("untrusted") || value.equals("duplicate")));
                echo.put("businessAuthorization", "business-session-marker".equals(headers.getFirst("Authorization")));
                echo.put("route", headers.getFirst("X-Gateway-Route-Id"));
                echo.put("traces", headers.get("X-Trace-Id"));
            }
            echo.put("method", exchange.getRequestMethod());
            echo.put("path", path);
            echo.put("query", exchange.getRequestURI().getRawQuery());
            echo.put("body", new String(requestBody, StandardCharsets.UTF_8));
            echo.put("traceId", exchange.getRequestHeaders().getFirst("X-Trace-Id"));
            echo.put("forwardedFor", exchange.getRequestHeaders().getFirst("X-Forwarded-For"));
            echo.put("forwardedHost", exchange.getRequestHeaders().getFirst("X-Forwarded-Host"));
            echo.put("forwardedProto", exchange.getRequestHeaders().getFirst("X-Forwarded-Proto"));
            echo.put("apiKeyId", exchange.getRequestHeaders().getFirst("X-Gateway-Api-Key-Id"));
            echo.put("owner", exchange.getRequestHeaders().getFirst("X-Gateway-Owner"));
            echo.put("apiKey", exchange.getRequestHeaders().getFirst("X-API-Key"));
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
