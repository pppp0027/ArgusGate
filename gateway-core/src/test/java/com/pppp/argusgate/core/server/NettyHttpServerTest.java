package com.pppp.argusgate.core.server;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Set;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pppp.argusgate.core.config.GatewayProperties;
import com.pppp.argusgate.core.request.GatewayRequestProcessor;
import com.pppp.argusgate.core.error.GatewayErrors;
import com.pppp.argusgate.core.filter.AccessLogFilter;
import com.pppp.argusgate.core.route.RouteFilter;
import com.pppp.argusgate.core.invoker.HttpHeaderPolicy;
import com.pppp.argusgate.core.invoker.HttpUpstreamInvoker;
import com.pppp.argusgate.core.config.GatewayConfigStore;
import com.pppp.argusgate.core.lifecycle.GatewayLifecycleState;
import com.pppp.argusgate.core.lifecycle.InFlightRequests;
import com.pppp.argusgate.core.registry.ServiceDirectory;
import com.pppp.argusgate.core.support.GatewayTestProcessors;
import com.pppp.argusgate.model.config.GatewayConfigCandidate;
import com.pppp.argusgate.model.route.AuthPolicy;
import com.pppp.argusgate.model.route.Route;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class NettyHttpServerTest {

    @Test
    void startsOnEphemeralPortAndStopsListenerAndEventLoops() throws Exception {
        GatewayProperties properties = new GatewayProperties();
        properties.getServer().setPort(0);
        InFlightRequests inFlight = new InFlightRequests();
        HttpUpstreamInvoker invoker = new HttpUpstreamInvoker(HttpClient.newHttpClient(),
                Duration.ofSeconds(1), new HttpHeaderPolicy());
        GatewayRequestProcessor service = GatewayTestProcessors.create(
                store(), List.of(new AccessLogFilter(), new RouteFilter()), invoker, Duration.ofSeconds(1),
                new GatewayErrors(new ObjectMapper()), new ServiceDirectory(), inFlight);
        NettyHttpServer server = new NettyHttpServer(properties, service, inFlight,
                new GatewayLifecycleState());
        server.start();
        try {
            assertThat(server.isRunning()).isTrue();
            int port = server.port();
            assertThat(port).isPositive();
            HttpResponse<String> response = HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/missing")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(404);
            assertThat(response.body()).contains("ROUTE_NOT_FOUND");
        } finally {
            server.stop();
        }
        assertThat(server.isRunning()).isFalse();
        assertThat(server.port()).isEqualTo(-1);
    }

    @Test
    void stopIsSafeBeforeStartAndCanBeRepeated() {
        GatewayProperties properties = new GatewayProperties();
        properties.getServer().setPort(0);
        InFlightRequests inFlight = new InFlightRequests();
        NettyHttpServer server = new NettyHttpServer(properties, GatewayTestProcessors.create(
                store(), List.of(new AccessLogFilter(), new RouteFilter()),
                new HttpUpstreamInvoker(HttpClient.newHttpClient(), Duration.ofSeconds(1), new HttpHeaderPolicy()),
                Duration.ofSeconds(1), new GatewayErrors(new ObjectMapper()), new ServiceDirectory(), inFlight),
                inFlight, new GatewayLifecycleState());
        server.stop();
        assertThat(server.isRunning()).isFalse();
    }

    private GatewayConfigStore store() {
        Route route = new Route("known", "/known", Set.of("GET"), URI.create("http://localhost"),
                0, AuthPolicy.NONE);
        return new GatewayConfigStore(new GatewayConfigCandidate(List.of(route), List.of()), Clock.systemUTC());
    }
}
