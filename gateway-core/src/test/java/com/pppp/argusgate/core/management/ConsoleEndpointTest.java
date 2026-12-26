package com.pppp.argusgate.core.management;

import java.math.BigInteger;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pppp.argusgate.core.config.GatewayConfigStore;
import com.pppp.argusgate.core.llm.quota.TokenQuota;
import com.pppp.argusgate.core.registry.InstanceHealthSettings;
import com.pppp.argusgate.core.registry.InstanceHealthState.ProbeState;
import com.pppp.argusgate.core.registry.ServiceDirectory;
import com.pppp.argusgate.core.registry.UpstreamInstance;
import com.pppp.argusgate.core.resilience.AttemptOutcome;
import com.pppp.argusgate.model.auth.ApiKey;
import com.pppp.argusgate.model.config.GatewayConfigCandidate;
import com.pppp.argusgate.model.config.GatewayConfigCapabilities;
import com.pppp.argusgate.model.route.AuthPolicy;
import com.pppp.argusgate.model.route.LlmModel;
import com.pppp.argusgate.model.route.Route;
import com.pppp.argusgate.model.route.UpstreamTarget;
import io.micrometer.core.instrument.Timer;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ConsoleEndpointTest {
    @Test
    void routeQuerySeparatesLatencyStatusesAndQpsAndRejectsUnknownIds() {
        var routes = List.of("zhimesh", "other").stream().map(name -> new Route(name, "/" + name,
                Set.of("GET"), URI.create("http://localhost:8082"), 0, AuthPolicy.NONE)).toList();
        var store = new GatewayConfigStore(new GatewayConfigCandidate(routes, List.of()), Clock.systemUTC());
        var clock = mock(Clock.class);
        when(clock.millis()).thenReturn(0L, 5000L, 5000L, 5000L, 305000L);
        var registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        try (var sampler = new ConsoleMetricsSampler(registry, clock)) {
            var endpoint = new ConsoleEndpoint(sampler, store, null, null, null, null);
            for (String name : List.of("zhimesh", "other")) {
                boolean selected = name.equals("zhimesh");
                registry.counter("argusgate.http.requests", "route", name, "status", selected ? "200" : "404",
                        "outcome", selected ? "success" : "failure").increment(selected ? 5 : 10);
                Timer.builder("argusgate.http.request.duration").tag("route", name)
                        .serviceLevelObjectives(Duration.ofMillis(10), Duration.ofMillis(100))
                        .register(registry).record(Duration.ofMillis(selected ? 9 : 90));
            }
            sampler.sample();
            var response = endpoint.read("metrics", "5m", null, null, null, "zhimesh", null, null, null, null, null);
            var result = (ConsoleMetricsSnapshot) response.getBody();
            assertThat(result.requestCount()).isEqualTo(5);
            assertThat(result.statusDistribution()).containsExactlyEntriesOf(Map.of("200", 5L));
            assertThat(result.qps()).containsExactly(new ConsoleMetricsSnapshot.Point(5000, 1.0));
            assertThat(result.latencyMs().p50()).isEqualTo(5);
            assertThat(result.latencyMs().p95()).isEqualTo(9.5);
            assertThat(sampler.snapshot("5m").requestCount()).isEqualTo(15);
            assertThat(endpoint.read("metrics", "5m", null, null, null, "arbitrary-path",
                    null, null, null, null, null).getStatus()).isEqualTo(400);
            sampler.sample();
            var expired = endpoint.read("metrics", "5m", null, null, null, "zhimesh", null, null, null, null, null);
            assertThat(((ConsoleMetricsSnapshot) expired.getBody()).requestCount()).isZero();
        } finally {
            registry.close();
        }
    }

    @Test
    void boundedPagesIncludeEmptyServicesAndRedactInstanceIds() throws Exception {
        ServiceDirectory directory = new ServiceDirectory();
        directory.replace("demo", List.of(instance("private-id"), instance("second-id")));
        var result = ConsoleInstancesSnapshot.read(Set.of("absent", "demo"), directory, null, 1, 2);
        assertThat(result.total()).isEqualTo(3);
        assertThat(result.services()).hasSize(2);
        assertThat(result.services().get(0).instances()).isEmpty();
        assertThat(result.services().get(1).instances()).hasSize(1);
        String json = new ObjectMapper().writeValueAsString(result);
        assertThat(json).contains("[::1]:8082").doesNotContain("private-id", "second-id", "http://");
        var next = ConsoleInstancesSnapshot.read(Set.of("absent", "demo"), directory, null, 2, 2);
        assertThat(next.services().get(0).instances()).hasSize(1)
                .doesNotContainAnyElementsOf(result.services().get(1).instances());
    }

    @Test
    void addressExcludesUserInfoPathsAndQueryStrings() throws Exception {
        var directory = new ServiceDirectory();
        directory.replace("demo", List.of(new UpstreamInstance("demo", "raw-id",
                "private@demo.test/internal?token=hidden", 8082, 1, true, true, "http")));
        var result = ConsoleInstancesSnapshot.read(Set.of("demo"), directory, null, 1, 10);
        assertThat(result.services().get(0).instances()).singleElement()
                .extracting(ConsoleInstancesSnapshot.Instance::address).isEqualTo("demo.test:8082");
        assertThat(new ObjectMapper().writeValueAsString(result))
                .doesNotContain("private", "internal", "token", "hidden", "raw-id");
    }

    @Test
    void readingProbeStateNeverClaimsAPermitAndRecoveryClearsTheReason() {
        Clock clock = mock(Clock.class);
        Instant start = Instant.EPOCH;
        when(clock.instant()).thenReturn(start);
        var settings = new InstanceHealthSettings(1, Duration.ofSeconds(1), Duration.ofSeconds(2));
        var directory = new ServiceDirectory(settings, clock);
        directory.replace("demo", List.of(instance("private-id")));
        directory.recordAttempt(directory.selectForAttempt("demo", Set.of(), start).orElseThrow(), AttemptOutcome.FAILURE);
        var waiting = directory.snapshot("demo", 0, 1).instances().get(0).health();
        assertThat(waiting.ejectionReason()).isEqualTo("failure_threshold");
        assertThat(waiting.probeState()).isEqualTo(ProbeState.WAITING);
        when(clock.instant()).thenReturn(start.plusSeconds(1));
        assertThat(directory.snapshot("demo", 0, 1).instances().get(0).health().probeState())
                .isEqualTo(ProbeState.ELIGIBLE);
        var probe = directory.selectForAttempt("demo", Set.of(), clock.instant()).orElseThrow();
        assertThat(directory.snapshot("demo", 0, 1).instances().get(0).health().probeState())
                .isEqualTo(ProbeState.IN_FLIGHT);
        directory.recordAttempt(probe, AttemptOutcome.FAILURE);
        assertThat(directory.snapshot("demo", 0, 1).instances().get(0).health().ejectionReason())
                .isEqualTo("probe_failed");
        when(clock.instant()).thenReturn(start.plusSeconds(3));
        directory.recordAttempt(directory.selectForAttempt("demo", Set.of(), clock.instant()).orElseThrow(),
                AttemptOutcome.SUCCESS);
        var recovered = directory.snapshot("demo", 0, 1).instances().get(0).health();
        assertThat(recovered.ejectionReason()).isNull();
        assertThat(recovered.probeState()).isEqualTo(ProbeState.NONE);
    }

    @Test
    void llmQuotaEndpointResolvesHashInternallyAndRedactsIdentity() {
        String keyHash = "84a3441a2ab0ae44267ee4a2d80df899b645f71fec8b5d50547946fa820946cc";
        LlmModel model = new LlmModel("gpt-demo",
                new LlmModel.Deployment("fake", "fake-model"), null,
                new LlmModel.Quota(LlmModel.Dimension.OWNER, LlmModel.Window.DAILY, 1000, 256), null);
        Route route = new Route("chat-llm", "/v1/chat/completions", Set.of("POST"),
                new UpstreamTarget.Llm(List.of(model)), 0, AuthPolicy.API_KEY);
        ApiKey apiKey = new ApiKey("secret-key-id", "secret-owner", keyHash,
                ApiKey.Status.ACTIVE, null, Set.of("chat-llm"));
        GatewayConfigStore store = new GatewayConfigStore(
                new GatewayConfigCandidate(List.of(route), List.of(apiKey)),
                Clock.systemUTC(),
                new GatewayConfigCapabilities(false, true, false, true, Set.of("fake")),
                null);
        Instant start = Instant.parse("2026-12-19T00:00:00Z");
        Instant end = Instant.parse("2026-12-20T00:00:00Z");
        TokenQuota quota = new TokenQuota() {
            @Override
            public CompletableFuture<com.pppp.argusgate.core.llm.quota.Reservation> reserve(
                    String routeId, String logicalModel, String dimension, String identity,
                    long limit, long tokens, Duration maxDuration) {
                throw new AssertionError();
            }
            @Override
            public CompletableFuture<Void> settle(com.pppp.argusgate.core.llm.quota.Reservation r, long tokens) {
                throw new AssertionError();
            }
            @Override
            public CompletableFuture<Void> release(com.pppp.argusgate.core.llm.quota.Reservation r) {
                throw new AssertionError();
            }
            @Override
            public CompletableFuture<QuotaSnapshot> read(String routeId, String logicalModel, String dimension,
                                                         String identity) {
                assertThat(routeId).isEqualTo("chat-llm");
                assertThat(logicalModel).isEqualTo("gpt-demo");
                assertThat(dimension).isEqualTo("OWNER");
                assertThat(identity).isEqualTo("secret-owner");
                return CompletableFuture.completedFuture(new QuotaSnapshot(true,
                        BigInteger.valueOf(300), BigInteger.valueOf(50), BigInteger.valueOf(1000),
                        BigInteger.valueOf(42000), start, end));
            }
        };
        ConsoleEndpoint endpoint = new ConsoleEndpoint(
                new ConsoleMetricsSampler(null, Clock.systemUTC()), store, new ServiceDirectory(),
                null, new AccessLogBuffer(), quota);

        var ok = endpoint.read("llm-quota", null, null, null, null, "chat-llm",
                null, null, null, "gpt-demo", keyHash);
        assertThat(ok.getStatus()).isEqualTo(200);
        ConsoleLlmQuotaSnapshot body = (ConsoleLlmQuotaSnapshot) ok.getBody();
        assertThat(body.remaining()).isEqualTo("650");
        assertThat(body.used()).isEqualTo("300");
        assertThat(body.reserved()).isEqualTo("50");
        assertThat(body.costMicrounits()).isEqualTo("42000");
        assertThat(body.toString()).doesNotContain("secret-key-id", "secret-owner");

        assertThat(endpoint.read("llm-quota", null, null, null, null, "chat-llm",
                null, null, null, "gpt-demo", "not-a-hash").getStatus()).isEqualTo(400);
        assertThat(endpoint.read("llm-quota", null, null, null, null, "missing",
                null, null, null, "gpt-demo", keyHash).getStatus()).isEqualTo(404);
        assertThat(endpoint.read("llm-quota", null, null, null, null, "chat-llm",
                null, null, null, "missing", keyHash).getStatus()).isEqualTo(404);
    }

    private UpstreamInstance instance(String id) {
        return new UpstreamInstance("demo", id, "::1", 8082, 1, true, true, "http");
    }
}
