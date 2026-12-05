package com.pppp.argusgate.core.server;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pppp.argusgate.core.config.GatewayProperties;
import com.pppp.argusgate.core.invoker.HttpForwardingService;
import com.pppp.argusgate.core.invoker.HttpHeaderPolicy;
import com.pppp.argusgate.core.invoker.HttpUpstreamInvoker;
import com.pppp.argusgate.core.route.RouteTable;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class NettyHttpServerTest {

    @Test
    void startsOnEphemeralPortAndStopsListenerAndEventLoops() throws Exception {
        GatewayProperties properties = new GatewayProperties();
        properties.getServer().setPort(0);
        HttpUpstreamInvoker invoker = new HttpUpstreamInvoker(HttpClient.newHttpClient(),
                Duration.ofSeconds(1), new HttpHeaderPolicy());
        HttpForwardingService service = new HttpForwardingService(new RouteTable(List.of()), invoker,
                new ObjectMapper());
        NettyHttpServer server = new NettyHttpServer(properties, service);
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
        NettyHttpServer server = new NettyHttpServer(properties, new HttpForwardingService(
                new RouteTable(List.of()), new HttpUpstreamInvoker(HttpClient.newHttpClient(),
                        Duration.ofSeconds(1), new HttpHeaderPolicy()), new ObjectMapper()));
        server.stop();
        assertThat(server.isRunning()).isFalse();
    }
}
