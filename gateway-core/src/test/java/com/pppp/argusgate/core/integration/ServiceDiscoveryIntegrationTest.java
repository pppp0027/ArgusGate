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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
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
import com.pppp.argusgate.core.support.GatewayTestProcessors;
import com.pppp.argusgate.core.registry.ServiceDirectory;
import com.pppp.argusgate.core.registry.UpstreamInstance;
import com.pppp.argusgate.core.route.RouteFilter;
import com.pppp.argusgate.core.server.NettyHttpServer;
import com.pppp.argusgate.model.config.GatewayConfigCandidate;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.util.unit.DataSize;

import static org.assertj.core.api.Assertions.assertThat;

class ServiceDiscoveryIntegrationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static ExecutorService executor;
    private static HttpServer upstream;
    private static NettyHttpServer gateway;
    private static HttpClient client;
    private static int gatewayPort;
    private static final ListAppender<ILoggingEvent> LOGS = new ListAppender<>();

    @BeforeAll
    static void startStack() throws Exception {
        executor = Executors.newCachedThreadPool();
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.setExecutor(executor);
        upstream.createContext("/", ServiceDiscoveryIntegrationTest::handle);
        upstream.start();
        int upstreamPort = upstream.getAddress().getPort();

        GatewayProperties properties = new GatewayProperties();
        properties.getServer().setPort(0);
        properties.getServer().setMaxRequestSize(DataSize.ofMegabytes(1));
        properties.getUpstream().setConnectTimeout(Duration.ofMillis(300));
        properties.getUpstream().setResponseTimeout(Duration.ofMillis(300));
        properties.getRoutes().add(route("good", "/api/good/**", "lb://good-service"));
        GatewayProperties.RouteProperties slow = route("slow", "/api/slow/**", "lb://slow-service");
        slow.setStripPrefix(0);
        properties.getRoutes().add(slow);
        properties.getRoutes().add(route("down", "/api/down/**", "lb://down-service"));
        properties.getRoutes().add(route("empty", "/api/empty/**", "lb://empty-service"));
        properties.getRoutes().add(route("static", "/api/static/**",
                "http://127.0.0.1:" + upstreamPort));

        ServiceDirectory directory = new ServiceDirectory();
        directory.replace("good-service", List.of(instance("good-service", "good-1", upstreamPort)));
        directory.replace("slow-service", List.of(instance("slow-service", "slow-1", upstreamPort)));
        directory.replace("down-service", List.of(instance("down-service", "down-1", 1)));

        HttpUpstreamInvoker invoker = new HttpUpstreamInvoker(HttpClient.newBuilder()
                .connectTimeout(properties.getUpstream().getConnectTimeout())
                .version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER).build(),
                properties.getUpstream().getResponseTimeout(), new HttpHeaderPolicy());
        GatewayConfigStore store = new GatewayConfigStore(
                new GatewayConfigCandidate(properties.toCandidate().routes(), List.of()),
                Clock.systemUTC(), true, null);
        GatewayErrors errors = new GatewayErrors(MAPPER);
        InFlightRequests inFlight = new InFlightRequests();
        gateway = new NettyHttpServer(properties, GatewayTestProcessors.create(store,
                List.of(new AccessLogFilter(), new RouteFilter(), new ApiKeyFilter()), invoker,
                properties.getUpstream().getResponseTimeout(), errors, directory, inFlight),
                inFlight, new GatewayLifecycleState());
        Logger logger = (Logger) LoggerFactory.getLogger(AccessLogFilter.class);
        LOGS.start();
        logger.addAppender(LOGS);
        gateway.start();
        gatewayPort = gateway.port();
        client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(2)).build();
    }

    @AfterAll
    static void stopStack() {
        Logger logger = (Logger) LoggerFactory.getLogger(AccessLogFilter.class);
        logger.detachAppender(LOGS);
        LOGS.stop();
        if (gateway != null) {
            gateway.stop();
        }
        if (upstream != null) {
            upstream.stop(0);
        }
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    @Test
    void discoveredRouteForwardsAndLogsServiceAndInstance() throws Exception {
        HttpResponse<String> response = send("/api/good/echo");
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo("ok:/echo");
        assertThat(LOGS.list.stream().map(ILoggingEvent::getFormattedMessage)
                .filter(message -> message.contains("routeId=good ")))
                .anySatisfy(message -> assertThat(message)
                        .contains("upstreamService=good-service", "upstreamInstance=good-1", "upstreamAttempts=1"));
    }

    @Test
    void staticRouteKeepsExplicitLogPlaceholders() throws Exception {
        HttpResponse<String> response = send("/api/static/echo");
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(LOGS.list.stream().map(ILoggingEvent::getFormattedMessage)
                .filter(message -> message.contains("routeId=static ")))
                .anySatisfy(message -> assertThat(message)
                        .contains("upstreamService=-", "upstreamInstance=-"));
    }

    @Test
    void noSelectableInstanceReturns503JsonWithTraceId() throws Exception {
        HttpResponse<String> response = send("/api/empty/echo");
        assertThat(response.statusCode()).isEqualTo(503);
        JsonNode error = MAPPER.readTree(response.body());
        assertThat(error.get("code").asText()).isEqualTo("SERVICE_UNAVAILABLE");
        assertThat(error.get("traceId").asText()).isNotBlank();
        assertThat(response.headers().firstValue("X-Trace-Id")).contains(error.get("traceId").asText());
        assertThat(response.body()).doesNotContain("empty-service", "nacos", "127.0.0.1");
        assertThat(LOGS.list.stream().map(ILoggingEvent::getFormattedMessage)
                .filter(message -> message.contains("routeId=empty ")))
                .anySatisfy(message -> assertThat(message)
                        .contains("upstreamService=empty-service", "upstreamInstance=-", "upstreamAttempts=0"));
    }

    @Test
    void selectedInstanceConnectionFailureRemains502() throws Exception {
        assertThat(send("/api/down/echo").statusCode()).isEqualTo(502);
    }

    @Test
    void selectedInstanceResponseTimeoutRemains504() throws Exception {
        assertThat(send("/api/slow/echo").statusCode()).isEqualTo(504);
    }

    private static HttpResponse<String> send(String path) throws IOException, InterruptedException {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + gatewayPort + path))
                .timeout(Duration.ofSeconds(3)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private static GatewayProperties.RouteProperties route(String id, String pattern, String upstream) {
        GatewayProperties.RouteProperties route = new GatewayProperties.RouteProperties();
        route.setRouteId(id);
        route.setPathPattern(pattern);
        route.setMethods(List.of("GET"));
        route.setUpstreamUri(URI.create(upstream));
        route.setStripPrefix(2);
        route.setAuthPolicy("NONE");
        return route;
    }

    private static UpstreamInstance instance(String service, String id, int port) {
        return new UpstreamInstance(service, id, "127.0.0.1", port, 1, true, true, "http");
    }

    private static void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            String path = exchange.getRequestURI().getPath();
            if (path.contains("slow")) {
                try {
                    Thread.sleep(800);
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                }
            }
            byte[] body = ("ok:" + path).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
        }
    }
}
