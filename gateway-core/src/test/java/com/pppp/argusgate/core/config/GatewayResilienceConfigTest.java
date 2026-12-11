package com.pppp.argusgate.core.config;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.pppp.argusgate.core.observability.ObservationHandle;
import com.pppp.argusgate.model.config.GatewayConfigCandidate;
import com.pppp.argusgate.model.config.GatewayConfigJsonCodec;
import com.pppp.argusgate.model.route.ResiliencePolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.io.ClassPathResource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GatewayResilienceConfigTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2030-01-01T00:00:00Z"), ZoneOffset.UTC);
    private static final String POLICY = """
            {
              "timeout-ms": 2000,
              "retry": {"max-attempts": 3, "initial-backoff-ms": 50, "max-backoff-ms": 500},
              "circuit-breaker": {
                "sliding-window-size": 20,
                "minimum-calls": 10,
                "failure-rate-threshold": 50,
                "wait-duration-in-open-state-ms": 30000,
                "permitted-calls-in-half-open": 3
              }
            }
            """;

    @Test
    void yamlAndNacosJsonCompileTheSameResiliencePolicyAndStaticRevision() throws Exception {
        var yaml = yamlCandidate(POLICY);
        var json = jsonCandidate(POLICY);
        assertThat(yaml).isEqualTo(json);
        var yamlSnapshot = new GatewayConfigStore(yaml, CLOCK).current();
        var jsonSnapshot = new GatewayConfigStore(json, CLOCK, false,
                GatewayConfigOrigin.nacos(document(POLICY))).current();
        assertThat(policy(yamlSnapshot)).isEqualTo(policy(jsonSnapshot));
        assertThat(policy(yamlSnapshot).timeout()).isEqualTo(Duration.ofSeconds(2));
        assertThat(policy(yamlSnapshot).retry().maxAttempts()).isEqualTo(3);
        assertThat(policy(yamlSnapshot).circuitBreaker().minimumCalls()).isEqualTo(10);
        assertThat(yamlSnapshot.origin()).isEqualTo(GatewayConfigOrigin.staticConfig(json));
        assertThat(jsonSnapshot.origin()).isEqualTo(GatewayConfigOrigin.nacos(document(POLICY)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"timeout-ms\":10}", "{\"timeout-ms\":30000}",
            "{\"retry\":{\"max-attempts\":1,\"initial-backoff-ms\":0,\"max-backoff-ms\":0}}",
            "{\"retry\":{\"max-attempts\":3,\"initial-backoff-ms\":5000,\"max-backoff-ms\":10000}}",
            "{\"circuit-breaker\":{\"sliding-window-size\":5,\"minimum-calls\":1,\"failure-rate-threshold\":1,\"wait-duration-in-open-state-ms\":100,\"permitted-calls-in-half-open\":1}}",
            "{\"circuit-breaker\":{\"sliding-window-size\":1000,\"minimum-calls\":1000,\"failure-rate-threshold\":100,\"wait-duration-in-open-state-ms\":600000,\"permitted-calls-in-half-open\":20}}"})
    void acceptsEveryPolicyBoundaryAndOptionalSubPolicy(String policy) throws Exception {
        assertThat(yamlCandidate(policy)).isEqualTo(jsonCandidate(policy));
    }

    @ParameterizedTest
    @MethodSource("invalidNumbers")
    void yamlAndJsonRejectEveryOutOfRangeNumericField(String field, int value) throws Exception {
        String changed = changed(POLICY, field, value);
        assertThatIllegalArgumentException().isThrownBy(() -> jsonCandidate(changed))
                .withMessageContaining("$.routes[0].resilience");
        assertThatThrownBy(() -> yamlCandidate(changed))
                .hasMessageContaining("argusgate.routes[0].resilience");
    }

    static Stream<Arguments> invalidNumbers() {
        return Stream.of(
                Arguments.of("timeout-ms", 9), Arguments.of("timeout-ms", 30001),
                Arguments.of("max-attempts", 0), Arguments.of("max-attempts", 4),
                Arguments.of("initial-backoff-ms", -1), Arguments.of("initial-backoff-ms", 5001),
                Arguments.of("max-backoff-ms", -1), Arguments.of("max-backoff-ms", 49),
                Arguments.of("max-backoff-ms", 10001),
                Arguments.of("sliding-window-size", 4), Arguments.of("sliding-window-size", 1001),
                Arguments.of("minimum-calls", 0), Arguments.of("minimum-calls", 21),
                Arguments.of("failure-rate-threshold", 0), Arguments.of("failure-rate-threshold", 101),
                Arguments.of("wait-duration-in-open-state-ms", 99),
                Arguments.of("wait-duration-in-open-state-ms", 600001),
                Arguments.of("permitted-calls-in-half-open", 0), Arguments.of("permitted-calls-in-half-open", 21));
    }

    @ParameterizedTest
    @ValueSource(strings = {"max-attempts", "initial-backoff-ms", "max-backoff-ms", "sliding-window-size",
            "minimum-calls", "failure-rate-threshold", "wait-duration-in-open-state-ms", "permitted-calls-in-half-open"})
    void yamlAndJsonRequireAllFieldsOfDeclaredRetryAndCircuitPolicies(String field) throws Exception {
        ObjectNode policy = (ObjectNode) JSON.readTree(POLICY);
        parent(policy, field).remove(field);
        String changed = JSON.writeValueAsString(policy);
        assertThatIllegalArgumentException().isThrownBy(() -> jsonCandidate(changed))
                .withMessageContaining(field);
        assertThatThrownBy(() -> yamlCandidate(changed))
                .hasMessageContaining(field.replace("-ms", ""));
    }

    @ParameterizedTest
    @MethodSource("invalidJsonPolicies")
    void jsonRejectsEmptyMissingUnknownDuplicateAndWronglyTypedPoliciesWithoutEchoingValues(String policy) {
        assertThatIllegalArgumentException().isThrownBy(() -> jsonCandidate(policy))
                .withMessageContaining("$.routes[0].resilience")
                .withMessageNotContaining("test-only-secret-value");
    }

    static Stream<String> invalidJsonPolicies() {
        return Stream.of("{}", "null", "[]", "false", "{\"timeout-ms\":null}",
                "{\"timeout-ms\":\"test-only-secret-value\"}", "{\"timeout-ms\":2.5}",
                "{\"timeout-ms\":true}", "{\"timeout-ms\":2147483648}",
                "{\"timeout-ms\":100,\"timeout-ms\":200}", "{\"timeoutMs\":2000}",
                "{\"retry\":{}}", "{\"retry\":null}", "{\"retry\":[]}",
                "{\"retry\":{\"maxAttempts\":3,\"initial-backoff-ms\":0,\"max-backoff-ms\":0}}",
                "{\"retry\":{\"max-attempts\":3,\"max-attempts\":2,\"initial-backoff-ms\":0,\"max-backoff-ms\":0}}",
                POLICY.replace("\"max-attempts\": 3", "\"max-attempts\": \"3\""),
                POLICY.replace("\"initial-backoff-ms\": 50", "\"initial-backoff-ms\": []"),
                POLICY.replace("\"max-backoff-ms\": 500", "\"max-backoff-ms\": false"),
                POLICY.replace("\"max-backoff-ms\": 500", "\"max-backoff-ms\": 500, \"unknown\": \"test-only-secret-value\""),
                "{\"circuit-breaker\":{}}", "{\"circuit-breaker\":null}", "{\"circuit-breaker\":[]}",
                POLICY.replace("\"minimum-calls\": 10", "\"minimum-calls\": 10, \"minimum-calls\": 11"),
                POLICY.replace("\"failure-rate-threshold\": 50", "\"failure-rate-threshold\": 50.5"),
                POLICY.replace("\"wait-duration-in-open-state-ms\": 30000", "\"wait-duration-in-open-state-ms\": \"30s\""),
                POLICY.replace("\"permitted-calls-in-half-open\": 3", "\"permitted-calls-in-half-open\": true"),
                POLICY.replace("\"sliding-window-size\": 20", "\"sliding-window-size\": 20, \"unknown\": \"test-only-secret-value\""));
    }

    @ParameterizedTest
    @ValueSource(strings = {"timeout-ms", "max-attempts", "initial-backoff-ms", "max-backoff-ms",
            "sliding-window-size", "minimum-calls", "failure-rate-threshold", "wait-duration-in-open-state-ms",
            "permitted-calls-in-half-open"})
    void eachResilienceFieldContributesToStaticRevision(String field) throws Exception {
        int replacement = switch (field) {
            case "timeout-ms" -> 2500;
            case "max-attempts" -> 2;
            case "initial-backoff-ms" -> 60;
            case "max-backoff-ms" -> 600;
            case "sliding-window-size" -> 21;
            case "minimum-calls" -> 9;
            case "failure-rate-threshold" -> 51;
            case "wait-duration-in-open-state-ms" -> 31000;
            case "permitted-calls-in-half-open" -> 4;
            default -> throw new AssertionError(field);
        };
        assertThat(GatewayConfigOrigin.staticConfig(jsonCandidate(changed(POLICY, field, replacement))))
                .isNotEqualTo(GatewayConfigOrigin.staticConfig(jsonCandidate(POLICY)));
    }

    @Test
    void addingRemovingAndChangingOptionalPoliciesChangesStaticRevision() {
        var none = jsonCandidate(null);
        var timeout = jsonCandidate("{\"timeout-ms\":2000}");
        var retryOnly = jsonCandidate("{\"retry\":{\"max-attempts\":1,\"initial-backoff-ms\":0,\"max-backoff-ms\":0}}");
        var circuitOnly = jsonCandidate(POLICY.replace("\"timeout-ms\": 2000,", "")
                .replace("\"retry\": {\"max-attempts\": 3, \"initial-backoff-ms\": 50, \"max-backoff-ms\": 500},", ""));
        assertThat(Stream.of(none, timeout, retryOnly, circuitOnly, jsonCandidate(POLICY))
                .map(GatewayConfigOrigin::staticConfig).distinct().count()).isEqualTo(5);
    }

    @Test
    void hotPublicationKeepsCapturedPolicyAndNotifiesAllRemainingListenersDespiteFailures() throws Exception {
        var store = new GatewayConfigStore(yamlCandidate(POLICY), CLOCK);
        var captured = store.current();
        List<GatewayConfigSnapshot> first = new ArrayList<>();
        List<GatewayConfigSnapshot> second = new ArrayList<>();
        ObservationHandle removeFirst = store.onPublish(first::add);
        store.onPublish(snapshot -> { throw new IllegalStateException("test-only-listener-failure"); });
        store.onPublish(second::add);
        assertThat(first).containsExactly(captured);
        assertThat(second).containsExactly(captured);

        store.update(jsonCandidate(changed(POLICY, "timeout-ms", 2500)));
        var published = store.current();
        assertThat(policy(captured).timeout()).isEqualTo(Duration.ofSeconds(2));
        assertThat(policy(published).timeout()).isEqualTo(Duration.ofMillis(2500));
        assertThat(first).containsExactly(captured, published);
        assertThat(second).containsExactly(captured, published);
        assertThat(published.origin()).isNotEqualTo(captured.origin());

        assertThatIllegalArgumentException().isThrownBy(
                () -> store.update(new GatewayConfigCandidate(List.of(), List.of())));
        assertThat(store.current()).isSameAs(published);
        assertThat(first).hasSize(2);
        assertThat(second).hasSize(2);
        removeFirst.close();
        removeFirst.close();
        store.update(jsonCandidate(null));
        assertThat(first).hasSize(2);
        assertThat(second).containsExactly(captured, published, store.current());
        assertThat(policy(store.current())).isNull();
        assertThat(store.current().version()).isEqualTo(3);
        assertThat(policy(captured).timeout()).isEqualTo(Duration.ofSeconds(2));
    }

    @Test
    void requestsCannotObserveNewSnapshotBeforePublicationListenersFinish() throws Exception {
        var store = new GatewayConfigStore(jsonCandidate(POLICY), CLOCK);
        var previous = store.current();
        var candidate = jsonCandidate(changed(POLICY, "timeout-ms", 2500));
        CountDownLatch listenerEntered = new CountDownLatch(1);
        CountDownLatch releaseListener = new CountDownLatch(1);
        CountDownLatch readerStarted = new CountDownLatch(1);
        store.onReconcile(snapshot -> {
            if (snapshot.version() == 2) {
                listenerEntered.countDown();
                try {
                    if (!releaseListener.await(5, TimeUnit.SECONDS)) {
                        throw new AssertionError("publication listener was not released");
                    }
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(exception);
                }
            }
        });
        var threads = Executors.newFixedThreadPool(2);
        try {
            var update = threads.submit(() -> store.update(candidate));
            assertThat(listenerEntered.await(5, TimeUnit.SECONDS)).isTrue();
            var read = threads.submit(() -> {
                readerStarted.countDown();
                return store.current();
            });
            assertThat(readerStarted.await(5, TimeUnit.SECONDS)).isTrue();
            try {
                // A reader can retain the previous snapshot or wait for reconciliation. Exposing
                // version 2 before its listeners complete would mix new policy with old state.
                assertThat(read.get(100, TimeUnit.MILLISECONDS)).isSameAs(previous);
            } catch (TimeoutException expected) {
                assertThat(read.isDone()).isFalse();
            }
            releaseListener.countDown();
            assertThat(update.get(5, TimeUnit.SECONDS).newVersion()).isEqualTo(2);
            read.get(5, TimeUnit.SECONDS);
            assertThat(policy(store.current()).timeout()).isEqualTo(Duration.ofMillis(2500));
        } finally {
            releaseListener.countDown();
            threads.shutdownNow();
            assertThat(threads.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void defaultYamlAndNacosHttpExamplesKeepResilienceAbsent() throws Exception {
        String yaml;
        try (var input = new ClassPathResource("application.yml").getInputStream()) {
            yaml = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        var environment = GatewayRouteYamlValidatorTest.yamlEnvironment(yaml);
        GatewayRouteYamlValidator.validate(environment);
        var properties = Binder.get(environment).bind("argusgate", GatewayProperties.class).get();
        assertThat(properties.getRoutes()).filteredOn(route -> route.getUpstreamUri() != null)
                .isNotEmpty().allSatisfy(route -> assertThat(route.getResilience()).isNull());
        Path reactor = Path.of(System.getProperty("maven.multiModuleProjectDirectory", "..")).toAbsolutePath();
        var example = JSON.readTree(Files.readString(reactor.resolve("deploy/nacos/argusgate-gateway.json")));
        assertThat(example.path("schemaVersion").intValue()).isEqualTo(1);
        assertThat(example.path("routes")).filteredOn(route -> route.has("upstream-uri"))
                .isNotEmpty().allSatisfy(route -> assertThat(route.has("resilience")).isFalse());
    }

    private static ResiliencePolicy policy(GatewayConfigSnapshot snapshot) {
        return snapshot.routes().match("GET", "/api/item").route().resiliencePolicy();
    }

    private static String changed(String source, String field, int value) throws Exception {
        ObjectNode policy = (ObjectNode) JSON.readTree(source);
        parent(policy, field).put(field, value);
        return JSON.writeValueAsString(policy);
    }

    private static ObjectNode parent(ObjectNode policy, String field) {
        if ("timeout-ms".equals(field)) {
            return policy;
        }
        return (ObjectNode) policy.get(field.contains("backoff") || field.equals("max-attempts")
                ? "retry" : "circuit-breaker");
    }

    private static GatewayConfigCandidate yamlCandidate(String jsonPolicy) throws Exception {
        String yamlPolicy = jsonPolicy.replaceAll("\"([a-z-]+)-ms\"\\s*:\\s*(-?[0-9]+)", "\"$1\": \"$2ms\"");
        String yaml = GatewayRouteYamlValidatorTest.routeYaml("resilience: " + yamlPolicy.strip().replace("\n", "\n      "));
        var environment = GatewayRouteYamlValidatorTest.yamlEnvironment(yaml);
        GatewayRouteYamlValidator.validate(environment);
        return Binder.get(environment).bind("argusgate", GatewayProperties.class).get().toCandidate();
    }

    private static GatewayConfigCandidate jsonCandidate(String policy) {
        return new GatewayConfigJsonCodec().parse(document(policy));
    }

    private static String document(String policy) {
        return """
                {"schemaVersion":1,"routes":[{
                  "route-id":"demo","path-pattern":"/api/**","methods":["GET"],
                  "upstream-uri":"http://localhost:12345","auth-policy":"NONE"
                %s}],"api-keys":[]}
                """.formatted(policy == null ? "" : ",\"resilience\":" + policy);
    }
}
