package com.pppp.argusgate.core.config;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.env.OriginTrackedMapPropertySource;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.origin.OriginTrackedValue;
import org.springframework.boot.origin.TextResourceOrigin;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ByteArrayResource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class GatewayRouteYamlValidatorTest {

    static final String ROUTE = """
            route-id: demo
            path-pattern: /api/**
            methods: [GET]
            upstream-uri: http://localhost:12345
            auth-policy: NONE
            """;
    static final String RETRY = "{max-attempts: 3, initial-backoff: 50ms, max-backoff: 500ms}";
    static final String CIRCUIT = "{sliding-window-size: 20, minimum-calls: 10, failure-rate-threshold: 50, "
            + "wait-duration-in-open-state: 30s, permitted-calls-in-half-open: 3}";

    @Test
    void uploadLimitBindsToRouteAndChangesRevision() throws Exception {
        var env = yamlEnvironment(routeYaml("max-request-size-bytes: 23068672"));
        GatewayRouteYamlValidator.validate(env);
        var properties = org.springframework.boot.context.properties.bind.Binder.get(env)
                .bind("argusgate", GatewayProperties.class).get();
        var candidate = properties.toCandidate();
        assertThat(candidate.routes().get(0).maxRequestSizeBytes()).isEqualTo(23068672);
        properties.getRoutes().get(0).setMaxRequestSizeBytes(null);
        assertThat(GatewayConfigOrigin.staticConfig(candidate))
                .isNotEqualTo(GatewayConfigOrigin.staticConfig(properties.toCandidate()));
    }

    @Test
    void permitsAnchorsAliasesAndMergesAtEveryRelevantLevel() throws Exception {
        String yaml = """
                retry: &retry {max-attempts: 3, initial-backoff: 50ms, max-backoff: 500ms}
                policy: &policy
                  timeout: 2s
                  retry: *retry
                base: &base
                  path-pattern: /api/**
                  methods: &methods [GET]
                  upstream-uri: http://localhost:12345
                  auth-policy: NONE
                  resilience: &resilience
                    <<: *policy
                    timeout: 1s
                route-list: &routes
                  - <<: *base
                    route-id: first
                  - <<: *base
                    route-id: second
                    path-pattern: /other/**
                    methods: *methods
                    resilience: *resilience
                gateway: &gateway
                  routes: *routes
                defaults: &defaults
                  argusgate:
                    <<: *gateway
                <<: *defaults
                """;
        var environment = yamlEnvironment(yaml);
        assertThatCode(() -> GatewayRouteYamlValidator.validate(environment)).doesNotThrowAnyException();
        var routes = org.springframework.boot.context.properties.bind.Binder.get(environment)
                .bind("argusgate", GatewayProperties.class).get().toCandidate().routes();
        assertThat(routes).hasSize(2);
        assertThat(routes).allSatisfy(route -> assertThat(route.resiliencePolicy().timeout()).hasSeconds(1));
    }

    @Test
    void keepsSpringPlaceholdersWorkingForRouteDurationAndIntegerValues() throws Exception {
        var environment = yamlEnvironment(routeYaml("""
                resilience:
                  timeout: ${TEST_ROUTE_TIMEOUT:2s}
                  retry:
                    max-attempts: ${TEST_ROUTE_ATTEMPTS:3}
                    initial-backoff: ${TEST_ROUTE_INITIAL_BACKOFF:50ms}
                    max-backoff: 500ms
                """.stripTrailing().replace("\n", "\n      ")));
        environment.getPropertySources().addFirst(new MapPropertySource("test-overrides",
                Map.of("TEST_ROUTE_TIMEOUT", "1500ms", "TEST_ROUTE_ATTEMPTS", "2")));
        GatewayRouteYamlValidator.validate(environment);
        var policy = org.springframework.boot.context.properties.bind.Binder.get(environment)
                .bind("argusgate", GatewayProperties.class).get().toCandidate().routes().get(0).resiliencePolicy();
        assertThat(policy.timeout()).hasMillis(1500);
        assertThat(policy.retry().maxAttempts()).isEqualTo(2);
        assertThat(policy.retry().initialBackoff()).hasMillis(50);
    }

    @Test
    void permitsMergeSequencePrecedenceAndExplicitOverrides() throws Exception {
        String yaml = """
                first: &first {timeout: 1s}
                second: &second {timeout: 2s, retry: %s}
                argusgate:
                  routes:
                    - %s
                      resilience:
                        <<: [*first, *second]
                """.formatted(RETRY, ROUTE.stripTrailing().replace("\n", "\n      "));
        var environment = yamlEnvironment(yaml);
        GatewayRouteYamlValidator.validate(environment);
        var policy = org.springframework.boot.context.properties.bind.Binder.get(environment)
                .bind("argusgate", GatewayProperties.class).get().toCandidate().routes().get(0).resiliencePolicy();
        assertThat(policy.timeout()).hasSeconds(1);
        assertThat(policy.retry().maxAttempts()).isEqualTo(3);
    }

    @ParameterizedTest
    @MethodSource("invalidShapes")
    void rejectsEmptyObjectsUnknownFieldsDuplicatesMissingFieldsAndWrongTypes(String policy, String field) {
        assertThatIllegalArgumentException().isThrownBy(() -> validateRaw(routeYaml("resilience: " + policy)))
                .withMessageContaining("argusgate.routes[0].resilience" + field)
                .withMessageNotContaining("test-only-secret-value");
    }

    static Stream<Arguments> invalidShapes() {
        return Stream.of(
                Arguments.of("{}", ""),
                Arguments.of("null", ""), Arguments.of("[]", ""), Arguments.of("false", ""),
                Arguments.of("{timeout: {}}", ".timeout"),
                Arguments.of("{timeout: [2s]}", ".timeout"),
                Arguments.of("{timeout: null}", ".timeout"),
                Arguments.of("{timeout: false}", ".timeout"),
                Arguments.of("{timeout: test-only-secret-value}", ".timeout"),
                Arguments.of("{timeout: 1s, timeout: 2s}", ".timeout"),
                Arguments.of("{timeOut: 2s}", ".timeOut"),
                Arguments.of("{unknown: test-only-secret-value}", ".unknown"),
                Arguments.of("{retry: {}}", ".retry"),
                Arguments.of("{retry: []}", ".retry"),
                Arguments.of("{retry: null}", ".retry"),
                Arguments.of("{retry: {max-attempts: 3, initial-backoff: 50ms}}", ".retry.max-backoff"),
                Arguments.of("{retry: {max-attempts: 3, initial-backoff: 50ms, max-backoff: 500ms, extra: 1}}", ".retry.extra"),
                Arguments.of("{retry: {max-attempts: 2, max-attempts: 3, initial-backoff: 0ms, max-backoff: 0ms}}", ".retry.max-attempts"),
                Arguments.of("{retry: {max-attempts: '3', initial-backoff: 0ms, max-backoff: 0ms}}", ".retry.max-attempts"),
                Arguments.of("{retry: {max-attempts: 2.5, initial-backoff: 0ms, max-backoff: 0ms}}", ".retry.max-attempts"),
                Arguments.of("{retry: {max-attempts: true, initial-backoff: 0ms, max-backoff: 0ms}}", ".retry.max-attempts"),
                Arguments.of("{circuit-breaker: {}}", ".circuit-breaker"),
                Arguments.of("{circuit-breaker: null}", ".circuit-breaker"),
                Arguments.of("{circuit-breaker: []}", ".circuit-breaker"),
                Arguments.of("{circuit-breaker: {sliding-window-size: 20}}", ".circuit-breaker."),
                Arguments.of("{circuit-breaker: " + CIRCUIT.replace("50,", "50.5,") + "}", ".circuit-breaker.failure-rate-threshold"),
                Arguments.of("{circuit-breaker: " + CIRCUIT.replace("30s", "[30s]") + "}", ".circuit-breaker.wait-duration-in-open-state"),
                Arguments.of("{circuit-breaker: " + CIRCUIT.replace("20,", "20, sliding-window-size: 30,") + "}", ".circuit-breaker.sliding-window-size"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"maxAttempts", "max_attempts", "Max-Attempts", "maxattempts"})
    void rejectsRelaxedFieldAliasesIncludingThoseInsideMergedMappings(String alias) {
        String yaml = "defaults: &defaults {" + alias + ": 3, initial-backoff: 0ms, max-backoff: 0ms}\n"
                + routeYaml("resilience: {retry: {<<: *defaults}}");
        assertThatIllegalArgumentException().isThrownBy(() -> validateRaw(yaml))
                .withMessageContaining("argusgate.routes[0].resilience.retry." + alias);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "resilience: {<<: {}}",
            "resilience: {retry: {<<: {}}}",
            "resilience: {circuit-breaker: {<<: {}}}",
            "resilience: {<<: {timeout: 1s, timeout: 2s}}",
            "resilience: {<<: {extra: 1}}",
            "resilience: {<<: [{timeout: 1s}, {extra: 1}]}",
            "resilience: {<<: 1}",
            "resilience: {<<: [1]}",
            "resilience: &cycle {<<: *cycle}",
            "resilience: {<<: {timeout: 1s}, <<: {timeout: 2s}}"})
    void validatesMergedContentAndRejectsInvalidOrRecursiveMerges(String field) {
        assertThatIllegalArgumentException().isThrownBy(() -> validateRaw(routeYaml(field)))
                .withMessageContaining("argusgate.routes[0].resilience");
    }

    @Test
    void aliasToAnEmptyObjectIsRejectedEvenWhenAnotherRouteHasACompletePolicy() {
        String yaml = "empty: &empty {}\n" + routeYaml("resilience: {timeout: 2s}")
                + "    - route-id: other\n      resilience: *empty\n";
        assertThatIllegalArgumentException().isThrownBy(() -> validateRaw(yaml))
                .withMessageContaining("argusgate.routes[1].resilience");
    }

    @ParameterizedTest
    @ValueSource(strings = {"argusgate.routes: {}", "argusgate.routes: 3", "argusgate:\n  routes: null",
            "argusgate:\n  routes: []", "argusgate:\n  routes: [3]"})
    void rejectsInvalidRouteListShapes(String yaml) {
        assertThatIllegalArgumentException().isThrownBy(() -> validateRaw(yaml))
                .withMessageContaining("argusgate.routes");
    }

    @ParameterizedTest
    @ValueSource(strings = {"route-id: first\n      route-id: second", "routeId: demo", "path_pattern: /api/**",
            "methods: GET", "methods: [3]", "route-id: 3", "strip-prefix: 1.5",
            "rate-limit: {}", "rate-limit: {capacity: 1, capacity: 2, refill-tokens: 1, refill-period: 1s, dimension: ROUTE}"})
    void validatesAllRouteObjectsAndScalarTypes(String field) {
        assertThatIllegalArgumentException().isThrownBy(() -> validateRaw("argusgate:\n  routes:\n    - " + field + "\n"))
                .withMessageContaining("argusgate.routes[0]");
    }

    @Test
    void dottedRouteListKeepsTheSameObjectValidation() throws Exception {
        String yaml = routeYaml("resilience: {timeout: 1s}")
                .replace("argusgate:\n  routes:", "argusgate.routes:");
        GatewayRouteYamlValidator.validate(yamlEnvironment(yaml));
        assertThatIllegalArgumentException().isThrownBy(() -> validateRaw(yaml.replace("{timeout: 1s}", "{}")))
                .withMessageContaining("argusgate.routes[0].resilience");
    }

    @Test
    void rejectsDuplicateRouteListsWithoutMakingUnrelatedMappingsStrict() {
        assertThatIllegalArgumentException().isThrownBy(() -> validateRaw("""
                argusgate:
                  routes: [{route-id: first}]
                  routes: [{route-id: second}]
                """))
                .withMessageContaining("argusgate.routes");
        assertThatCode(() -> validateRaw("unrelated: {setting: 1, setting: 2}\n"
                + routeYaml("resilience: {timeout: 1s}"))).doesNotThrowAnyException();
    }

    @Test
    void keepsEmptyObjectChecksScopedToEachRouteAndPropertySource() {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("argusgate.routes[0].resilience", "");
        values.put("argusgate.routes[1].resilience.timeout", "1s");
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("test", values));
        assertThatIllegalArgumentException().isThrownBy(() -> GatewayRouteYamlValidator.validate(environment))
                .withMessageContaining("argusgate.routes[0].resilience");
    }

    @ParameterizedTest
    @ValueSource(strings = {"argusgate.routes[0].resilience.retry.maxAttempts",
            "argusgate.routes[0].resilience.retry.max_attempts", "argusgate.routes[0].routeId",
            "argusgate.routes[0].methods[bad]", "argusgate.routes[0].resilience.timeout[0]",
            "argusgate.routes[0][0].resilience.timeout", "argusgate.routes[bad].resilience.timeout"})
    void rejectsMalformedFlattenedRouteFieldNames(String name) {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("test", Map.of(name, "1")));
        assertThatIllegalArgumentException().isThrownBy(() -> GatewayRouteYamlValidator.validate(environment))
                .withMessageContaining("argusgate.routes");
    }

    @Test
    void invalidOrUnresolvedPlaceholdersFailWithoutEchoingResolvedSecrets() throws Exception {
        var badInt = yamlEnvironment(routeYaml("""
                resilience:
                  retry:
                    max-attempts: ${TEST_SECRET_ATTEMPTS}
                    initial-backoff: 50ms
                    max-backoff: 500ms
                """.stripTrailing().replace("\n", "\n      ")));
        badInt.getPropertySources().addFirst(new MapPropertySource("secrets",
                Map.of("TEST_SECRET_ATTEMPTS", "test-only-secret-int")));
        assertThatIllegalArgumentException().isThrownBy(() -> GatewayRouteYamlValidator.validate(badInt))
                .withMessageContaining("argusgate.routes[0].resilience.retry.max-attempts")
                .withMessageNotContaining("test-only-secret-int");

        var badDuration = yamlEnvironment(routeYaml("resilience: {timeout: '${TEST_SECRET_TIMEOUT}'}"));
        badDuration.getPropertySources().addFirst(new MapPropertySource("secrets",
                Map.of("TEST_SECRET_TIMEOUT", "test-only-secret-duration")));
        assertThatIllegalArgumentException().isThrownBy(() -> GatewayRouteYamlValidator.validate(badDuration))
                .withMessageContaining("argusgate.routes[0].resilience.timeout")
                .withMessageNotContaining("test-only-secret-duration");

        var unresolved = yamlEnvironment(routeYaml("resilience: {timeout: '${UNSET_ROUTE_TIMEOUT}'}"));
        assertThatIllegalArgumentException().isThrownBy(() -> GatewayRouteYamlValidator.validate(unresolved))
                .withMessageContaining("argusgate.routes[0].resilience.timeout")
                .withMessageNotContaining("UNSET_ROUTE_TIMEOUT");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "argusgate.routes[1].route-id: demo\n",
            "argusgate.routes: [{route-id: demo}]\nargusgate.routes[0].path-pattern: /api/**\n",
            "argusgate.routes[0].route-id: demo\nargusgate.routes[0].methods[1]: GET\n",
            "argusgate.routes[0].route-id: demo\nargusgate.routes[0].resilience.timeout: 1s\nargusgate.routes[0].resilience: 2\n"
    })
    void rejectsMalformedOrMixedFlattenedYamlRouteShapes(String yaml) {
        assertThatIllegalArgumentException().isThrownBy(() -> validateRaw(yaml))
                .withMessageContaining("argusgate.routes");
    }

    @Test
    void validatesAndBindsTheCompleteGrayPolicy() throws Exception {
        var environment = yamlEnvironment(routeYaml("""
                gray:
                  baseline-version: v1
                  candidate-version: v2
                  candidate-basis-points: 500
                  key: HEADER
                  header-name: X-User-Id
                  fallback: FAIL
                """.stripTrailing().replace("\n", "\n      ")));

        GatewayRouteYamlValidator.validate(environment);
        var policy = org.springframework.boot.context.properties.bind.Binder.get(environment)
                .bind("argusgate", GatewayProperties.class).get().toCandidate().routes().get(0).grayPolicy();
        assertThat(policy.baselineVersion()).isEqualTo("v1");
        assertThat(policy.candidateVersion()).isEqualTo("v2");
        assertThat(policy.candidateBasisPoints()).isEqualTo(500);
        assertThat(policy.headerName()).isEqualTo("X-User-Id");
        assertThat(policy.fallback()).isEqualTo(com.pppp.argusgate.model.route.GrayFallback.FAIL);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "gray: {}",
            "gray: {baseline-version: v1, candidate-version: v2, candidate-basis-points: 500}",
            "gray: {baseline-version: v1, candidate-version: v2, candidate-basis-points: '500', key: OWNER}",
            "gray: {baseline-version: v1, candidate-version: v2, candidate-basis-points: 500, key: OWNER, unknown: 1}"
    })
    void rejectsIncompleteOrInvalidGrayPolicies(String field) {
        assertThatIllegalArgumentException().isThrownBy(() -> validateRaw(routeYaml(field)))
                .withMessageContaining("argusgate.routes[0].gray");
    }

    @Test
    void leavesUnrelatedApplicationPropertiesAndRelaxedNamesAlone() throws Exception {
        var environment = yamlEnvironment("""
                another-app:
                  unknown: {any-shape: [1, true]}
                argusgate:
                  server:
                    maxRequestSize: 2KB
                    ignored-setting: true
                  upstream:
                    response_timeout: 150ms
                """ + routeYaml("resilience: {timeout: 1s}").replace("argusgate:\n", ""));
        GatewayRouteYamlValidator.validate(environment);
        var properties = org.springframework.boot.context.properties.bind.Binder.get(environment)
                .bind("argusgate", GatewayProperties.class).get();
        assertThat(properties.getServer().getMaxRequestSize().toBytes()).isEqualTo(2048);
        assertThat(properties.getUpstream().getResponseTimeout()).hasMillis(150);
    }

    @Test
    void validatesAndBindsCatalogAndExtendedLlmRouteMetadata() throws Exception {
        String yaml = """
                argusgate:
                  routes:
                    - route-id: llm-models
                      path-pattern: /v1/models
                      methods: [GET]
                      auth-policy: API_KEY
                      llm-catalog: true
                    - route-id: llm-chat
                      path-pattern: /v1/chat/completions
                      methods: [POST]
                      auth-policy: API_KEY
                      max-request-size-bytes: 23068672
                      llm:
                        models:
                          - name: chat-v1
                            display-name: Chat V1
                            model-type: chat
                            primary: {provider: main, model: m1}
                            quota:
                              dimension: OWNER
                              window: DAILY
                              token-limit: 100000
                              max-output-tokens: 4096
                            capabilities:
                              input-modalities: [text, image]
                              output-modalities: [text]
                              context-window: 128000
                              max-output-tokens: 4096
                              tool-calling: true
                              structured-output: [json_object, json_schema]
                              web-search: false
                              thinking:
                                mode: OPTIONAL
                                supported-efforts: [low, medium, high]
                                default-effort: none
                                compatible-with-tools: true
                    - route-id: llm-emb
                      path-pattern: /v1/embeddings
                      methods: [POST]
                      auth-policy: API_KEY
                      llm:
                        models:
                          - name: emb-v1
                            model-type: embedding
                            primary: {provider: main, model: e1}
                            quota:
                              dimension: OWNER
                              window: DAILY
                              token-limit: 100000
                            spec:
                              dimension: 1536
                  api-keys:
                    - key-id: app
                      owner: team
                      key-hash: %s
                      status: ACTIVE
                      allowed-routes: [llm-models, llm-chat, llm-emb]
                """.formatted("a".repeat(64));
        var environment = yamlEnvironment(yaml);
        GatewayRouteYamlValidator.validate(environment);
        var candidate = org.springframework.boot.context.properties.bind.Binder.get(environment)
                .bind("argusgate", GatewayProperties.class).get().toCandidate();
        assertThat(candidate.routes()).hasSize(3);
        assertThat(candidate.routes().get(0).target()).isInstanceOf(
                com.pppp.argusgate.model.route.UpstreamTarget.LlmCatalog.class);
        assertThat(GatewayConfigOrigin.staticConfig(candidate).source()).isEqualTo("STATIC");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "argusgate.routes[0].llm.models[0].capabilities.thinking.unknown",
            "argusgate.routes[0].llm.models[0].spec.unknown",
            "argusgate.routes[0].llm.models[0].modelType"
    })
    void rejectsUnknownExtendedLlmFlattenedFieldNames(String name) {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("test", Map.of(name, "1")));
        assertThatIllegalArgumentException().isThrownBy(() -> GatewayRouteYamlValidator.validate(environment))
                .withMessageContaining("argusgate.routes[0].llm");
    }

    static String routeYaml(String field) {
        return "argusgate:\n  routes:\n    - " + ROUTE.stripTrailing().replace("\n", "\n      ")
                + "\n      " + field + "\n";
    }

    static StandardEnvironment yamlEnvironment(String yaml) throws Exception {
        StandardEnvironment environment = new StandardEnvironment();
        for (var source : new YamlPropertySourceLoader().load("test-yaml", resource(yaml))) {
            environment.getPropertySources().addLast(source);
        }
        return environment;
    }

    private static void validateRaw(String yaml) {
        var resource = resource(yaml);
        var origin = new TextResourceOrigin(resource, new TextResourceOrigin.Location(0, 0));
        StandardEnvironment environment = new StandardEnvironment();
        // A real origin-backed source preserves the original text even for duplicate keys that
        // Spring's loader would reject before producing flattened properties.
        environment.getPropertySources().addFirst(new OriginTrackedMapPropertySource("raw-yaml",
                Map.of("argusgate.routes[0].route-id", OriginTrackedValue.of("demo", origin))));
        GatewayRouteYamlValidator.validate(environment);
    }

    private static ByteArrayResource resource(String yaml) {
        return new ByteArrayResource(yaml.getBytes(StandardCharsets.UTF_8), "in-memory route YAML") {
            @Override
            public String getFilename() {
                return "routes.yml";
            }
        };
    }
}
