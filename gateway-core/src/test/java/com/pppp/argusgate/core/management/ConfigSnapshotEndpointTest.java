package com.pppp.argusgate.core.management;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.pppp.argusgate.model.config.GatewayConfigCapabilities;
import com.pppp.argusgate.core.config.GatewayConfigStore;
import com.pppp.argusgate.model.auth.ApiKey;
import com.pppp.argusgate.model.config.GatewayConfigCandidate;
import com.pppp.argusgate.model.route.AuthPolicy;
import com.pppp.argusgate.model.route.RateLimitDimension;
import com.pppp.argusgate.model.route.RateLimitPolicy;
import com.pppp.argusgate.model.route.ResiliencePolicy;
import com.pppp.argusgate.model.route.Route;
import com.pppp.argusgate.model.route.UpstreamTarget;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ConfigSnapshotEndpointTest {

    private static final String KEY_HASH = "c".repeat(64);
    private static final Clock CLOCK = Clock.fixed(java.time.Instant.parse("2026-12-07T04:05:06Z"), ZoneOffset.UTC);

    private static final Route STATIC_ROUTE = new Route("static-demo", "/api/static/**", Set.of("GET"),
            URI.create("http://10.20.30.40:8080/internal"), 1, AuthPolicy.API_KEY);
    private static final Route SERVICE_ROUTE = new Route("service-demo", "/api/service/**", Set.of("POST"),
            new UpstreamTarget.Service("demo-provider", "/base"), 2, AuthPolicy.NONE,
            new RateLimitPolicy(10, 2, Duration.ofSeconds(1), RateLimitDimension.ROUTE),
            new ResiliencePolicy(Duration.ofSeconds(2), null, null));
    private static final ApiKey API_KEY = new ApiKey("key-1", "team-a", KEY_HASH,
            ApiKey.Status.ACTIVE, null, Set.of("static-demo"));

    @Test
    void snapshotContainsOnlySafeRouteSummaries() {
        ConfigSnapshotEndpoint endpoint = new ConfigSnapshotEndpoint(store(candidate(STATIC_ROUTE, SERVICE_ROUTE)));

        Map<String, Object> snapshot = endpoint.snapshot();

        assertThat(snapshot).containsEntry("source", "STATIC")
                .containsEntry("routeCount", 2)
                .containsEntry("apiKeyCount", 1)
                .containsEntry("configVersion", 1L);
        assertThat((String) snapshot.get("sourceRevision")).hasSize(12).matches("[0-9a-f]{12}");
        assertThat(OffsetDateTime.parse((String) snapshot.get("loadedAt")).toInstant())
                .isEqualTo(CLOCK.instant());
        assertThat(snapshot.toString())
                .contains("static-demo", "service-demo")
                .doesNotContain(KEY_HASH, "team-a", "10.20.30.40", "internal", "key-1");

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> routes = (List<Map<String, Object>>) snapshot.get("routes");
        assertThat(routes).hasSize(2);
        assertThat(route(routes, "static-demo")).containsEntry("routeId", "static-demo")
                .containsEntry("targetKind", "STATIC")
                .containsEntry("authPolicy", "API_KEY")
                .containsEntry("rateLimitEnabled", false)
                .containsEntry("resilienceEnabled", false)
                .doesNotContainKeys("serviceName", "upstreamUri", "url", "keyHash");
        assertThat(route(routes, "service-demo")).containsEntry("routeId", "service-demo")
                .containsEntry("targetKind", "SERVICE")
                .containsEntry("serviceName", "demo-provider")
                .containsEntry("authPolicy", "NONE")
                .containsEntry("rateLimitEnabled", true)
                .containsEntry("resilienceEnabled", true)
                .doesNotContainKeys("upstreamUri", "url");
    }

    @Test
    void graySummaryContainsOnlyTheDeclaredVersionsRatioKeyTypeAndFallback() {
        Route grayRoute = new Route("gray-demo", "/api/gray/**", Set.of("GET"),
                new UpstreamTarget.Service("demo-provider", ""), 0, AuthPolicy.NONE, null, null,
                new com.pppp.argusgate.model.route.GrayPolicy("v1", "v2", 500,
                        com.pppp.argusgate.model.route.GrayKey.HEADER, "X-User-Id",
                        com.pppp.argusgate.model.route.GrayFallback.FAIL));
        ConfigSnapshotEndpoint endpoint = new ConfigSnapshotEndpoint(store(candidate(grayRoute)));

        Map<String, Object> snapshot = endpoint.snapshot();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> routes = (List<Map<String, Object>>) snapshot.get("routes");
        @SuppressWarnings("unchecked")
        Map<String, Object> gray = (Map<String, Object>) route(routes, "gray-demo").get("gray");

        assertThat(gray).containsEntry("baselineVersion", "v1")
                .containsEntry("candidateVersion", "v2")
                .containsEntry("candidateBasisPoints", 500)
                .containsEntry("key", "HEADER")
                .containsEntry("fallback", "FAIL")
                .doesNotContainKeys("headerName", "headerValue", "apiKeyId", "owner", "bucket");
        assertThat(snapshot.toString()).doesNotContain("X-User-Id");
    }

    @Test
    void dubboSummaryIncludesOnlyTheAllowlistedTargetIdentity() {
        var rpc = new Route("rpc", "/rpc", Set.of("POST"), new UpstreamTarget.Dubbo("rpc-provider",
                "com.example.EchoService", "echo", List.of("com.example.PrivatePayload"),
                "private-group", "private-version", true), 0, AuthPolicy.NONE);
        var store = new GatewayConfigStore(candidate(rpc), CLOCK, new GatewayConfigCapabilities(true, false, true), null);
        var snapshot = new ConfigSnapshotEndpoint(store).snapshot();
        @SuppressWarnings("unchecked")
        var summaries = (List<Map<String, Object>>) snapshot.get("routes");
        assertThat(summaries).singleElement().satisfies(summary -> assertThat(summary)
                .containsEntry("targetKind", "DUBBO").containsEntry("serviceName", "rpc-provider")
                .containsEntry("interfaceName", "com.example.EchoService").containsEntry("method", "echo")
                .doesNotContainKeys("group", "version", "parameterTypes", "upstreamUri", "idempotent"));
        assertThat(snapshot.toString()).doesNotContain("PrivatePayload", "private-group", "private-version");
    }

    @Test
    void committedUpdateIsVisibleAndRejectedUpdateKeepsPreviousSnapshot() {
        GatewayConfigStore store = store(candidate(STATIC_ROUTE));
        ConfigSnapshotEndpoint endpoint = new ConfigSnapshotEndpoint(store);

        assertThat(endpoint.snapshot()).containsEntry("configVersion", 1L).containsEntry("routeCount", 1);

        store.update(new GatewayConfigCandidate(List.of(STATIC_ROUTE, SERVICE_ROUTE), List.of(API_KEY)));
        assertThat(endpoint.snapshot()).containsEntry("configVersion", 2L).containsEntry("routeCount", 2)
                .containsEntry("apiKeyCount", 1);

        Route duplicate = new Route("static-demo", "/other/**", Set.of("GET"), URI.create("http://127.0.0.1:1"),
                0, AuthPolicy.NONE);
        assertThatThrownBy(() -> store.update(new GatewayConfigCandidate(
                List.of(STATIC_ROUTE, SERVICE_ROUTE, duplicate), List.of(API_KEY))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("route-id must be unique");

        assertThat(endpoint.snapshot()).containsEntry("configVersion", 2L).containsEntry("routeCount", 2);
    }

    private static Map<String, Object> route(List<Map<String, Object>> routes, String routeId) {
        return routes.stream().filter(route -> routeId.equals(route.get("routeId"))).findFirst().orElseThrow();
    }

    private static GatewayConfigStore store(GatewayConfigCandidate candidate) {
        return new GatewayConfigStore(candidate, CLOCK, new GatewayConfigCapabilities(true, true), null);
    }

    private static GatewayConfigCandidate candidate(Route... routes) {
        boolean protectedRoute = List.of(routes).stream().anyMatch(route -> route.authPolicy() == AuthPolicy.API_KEY);
        return new GatewayConfigCandidate(List.of(routes), protectedRoute ? List.of(API_KEY) : List.of());
    }
}
