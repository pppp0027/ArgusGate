package com.pppp.argusgate.core.management;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pppp.argusgate.core.server.NettyHttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Boots the real application with the business listener on an ephemeral port and the management
 * plane on a separate ephemeral loopback port. Nothing here depends on fixed external ports.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT, properties = {
        "server.port=-1",
        "management.server.port=0",
        "management.server.address=127.0.0.1",
        "argusgate.server.port=0",
        "argusgate.api-keys[0].key-id=local-demo",
        "argusgate.api-keys[0].owner=local",
        "argusgate.api-keys[0].key-hash=84a3441a2ab0ae44267ee4a2d80df899b645f71fec8b5d50547946fa820946cc",
        "argusgate.api-keys[0].status=ACTIVE",
        "argusgate.api-keys[0].allowed-routes[0]=demo-http"
})
class ManagementEndpointIntegrationTest {

    private final HttpClient client = HttpClient.newHttpClient();

    @LocalManagementPort
    private int managementPort;

    @Autowired
    private NettyHttpServer nettyServer;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void managementPlaneExposesReadOnlyEndpoints() throws Exception {
        HttpResponse<String> health = get(managementPort, "/actuator/health");
        assertThat(health.statusCode()).isEqualTo(200);
        assertThat(health.body()).contains("\"status\":\"UP\"", "\"argusgateLiveness\"",
                "\"argusgateReadiness\"");
        assertThat(get(managementPort, "/actuator/health/liveness").statusCode()).isEqualTo(200);
        assertThat(get(managementPort, "/actuator/health/readiness").body()).contains("\"status\":\"UP\"");

        // A business request creates the request counter/timer series the scrape must expose.
        assertThat(get(nettyServer.port(), "/not-a-route").statusCode()).isEqualTo(404);
        HttpResponse<String> prometheus = get(managementPort, "/actuator/prometheus");
        assertThat(prometheus.statusCode()).isEqualTo(200);
        assertThat(prometheus.headers().firstValue("Content-Type").orElse("")).startsWith("text/plain");
        assertThat(prometheus.body())
                .contains("argusgate_http_requests_total")
                .contains("argusgate_http_request_duration_seconds_bucket")
                .contains("argusgate_config_version")
                .contains("argusgate_dependency_state")
                .contains("route=\"unmatched\"");

        HttpResponse<String> snapshot = get(managementPort, "/actuator/configsnapshot");
        assertThat(snapshot.statusCode()).isEqualTo(200);
        @SuppressWarnings("unchecked")
        Map<String, Object> body = objectMapper.readValue(snapshot.body(), Map.class);
        assertThat(body).containsEntry("configVersion", 1).containsEntry("source", "STATIC")
                .containsEntry("routeCount", 1).containsEntry("apiKeyCount", 1);
        @SuppressWarnings("unchecked")
        Map<String, Object> route = ((java.util.List<Map<String, Object>>) body.get("routes")).get(0);
        assertThat(route).containsEntry("routeId", "demo-http").containsEntry("targetKind", "STATIC");
        assertThat(snapshot.body()).doesNotContain("localhost:8082", "keyHash", "owner").doesNotContain("84a3441a");

        for (String sensitive : new String[]{"env", "beans", "metrics", "loggers", "threaddump",
                "heapdump", "caches", "mappings", "configprops"}) {
            assertThat(get(managementPort, "/actuator/" + sensitive).statusCode())
                    .as("exposed sensitive endpoint %s", sensitive).isEqualTo(404);
        }
    }

    @Test
    void consoleValidatesParametersAndStaysOnManagementPort() throws Exception {
        String path = "/actuator/console/";
        for (String window : new String[]{"5m", "15m", "1h"}) {
            var response = get(managementPort, path + "metrics?window=" + window);
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(objectMapper.readTree(response.body()).path("window").asText()).isEqualTo(window);
        }
        assertThat(get(managementPort, path + "metrics").body()).contains("\"window\":\"5m\"");
        assertThat(get(managementPort, path + "metrics?window=2h").statusCode()).isEqualTo(400);
        assertThat(get(managementPort, path + "instances?size=101").statusCode()).isEqualTo(400);
        assertThat(get(managementPort, path + "instances?page=0").statusCode()).isEqualTo(400);
        assertThat(get(managementPort, path + "instances").body())
                .contains("\"discoveryEnabled\":false", "\"services\":[]");
        assertThat(get(managementPort, path + "logs?size=101").statusCode()).isEqualTo(400);
        assertThat(get(managementPort, path + "logs?from=bad-time").statusCode()).isEqualTo(400);
        assertThat(get(managementPort, path + "logs?page=1&size=10").statusCode()).isEqualTo(200);
        assertThat(get(managementPort, path + "llm-quota?routeId=demo&model=m&keyHash=bad").statusCode()).isEqualTo(400);
        assertThat(get(managementPort, path + "llm-quota?routeId=demo&model=m&keyHash="
                + "84a3441a2ab0ae44267ee4a2d80df899b645f71fec8b5d50547946fa820946cc").statusCode()).isEqualTo(503);
        assertThat(get(managementPort, path + "unknown").statusCode()).isEqualTo(404);
        assertThat(get(nettyServer.port(), path + "metrics").statusCode()).isEqualTo(404);
        assertThat(get(nettyServer.port(), path + "logs").statusCode()).isEqualTo(404);
        assertThat(get(nettyServer.port(), path + "llm-quota").statusCode()).isEqualTo(404);
    }

    @Test
    void businessRequestIsQueryableInLogsWithoutSensitiveFields() throws Exception {
        HttpResponse<String> business = get(nettyServer.port(), "/not-a-route");
        assertThat(business.statusCode()).isEqualTo(404);
        String traceId = business.headers().firstValue("X-Trace-Id").orElseThrow();

        HttpResponse<String> logs = get(managementPort, "/actuator/console/logs?traceId=" + traceId);
        assertThat(logs.statusCode()).isEqualTo(200);
        var root = objectMapper.readTree(logs.body());
        assertThat(root.path("total").asInt()).isEqualTo(1);
        assertThat(root.path("capacity").asInt()).isEqualTo(AccessLogBuffer.DEFAULT_CAPACITY);
        assertThat(root.path("items").get(0).path("traceId").asText()).isEqualTo(traceId);
        assertThat(root.path("items").get(0).path("status").asText()).isEqualTo("404");
        assertThat(logs.body()).doesNotContain("local-demo", "84a3441a", "\"owner\"", "\"clientIp\"", "\"apiKeyId\"");
    }

    @Test
    void businessAndManagementPlanesAreIsolated() throws Exception {
        assertThat(managementPort).isNotEqualTo(nettyServer.port());

        HttpResponse<String> actuatorOnBusiness = get(nettyServer.port(), "/actuator/health");
        assertThat(actuatorOnBusiness.statusCode()).isEqualTo(404);
        assertThat(actuatorOnBusiness.body()).doesNotContain("\"status\":\"UP\"");

        HttpResponse<String> routeOnManagement = get(managementPort, "/api/demo/echo");
        assertThat(routeOnManagement.statusCode()).isEqualTo(404);
    }

    private HttpResponse<String> get(int port, String path) throws IOException, InterruptedException {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
