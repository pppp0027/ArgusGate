package com.pppp.argusgate.core.config;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

import com.pppp.argusgate.model.auth.ApiKey;
import com.pppp.argusgate.model.route.AuthPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class GatewayPropertiesTest {

    // SHA-256 of the explicit test values "test-only-api-key" and "test-only-api-key-rotated".
    private static final String TEST_HASH = "84a3441a2ab0ae44267ee4a2d80df899b645f71fec8b5d50547946fa820946cc";
    private static final String ROTATED_TEST_HASH = "d03b302022e50ef68788f4d240f228d6c056baa5af9d869983cd8f27e52bc278";
    private static final String[] KEY_PROPERTIES = {
            "argusgate.api-keys[0].key-id=test-key",
            "argusgate.api-keys[0].owner=test-owner",
            "argusgate.api-keys[0].key-hash=" + TEST_HASH,
            "argusgate.api-keys[0].status=ACTIVE",
            "argusgate.api-keys[0].allowed-routes[0]=demo"
    };

    private final ApplicationContextRunner routeRunner = new ApplicationContextRunner()
            .withUserConfiguration(GatewayConfiguration.class)
            .withPropertyValues("argusgate.server.port=0", "spring.main.web-application-type=none",
                    "argusgate.routes[0].route-id=demo", "argusgate.routes[0].path-pattern=/api/**",
                    "argusgate.routes[0].methods[0]=GET", "argusgate.routes[0].upstream-uri=http://localhost:12345");
    private final ApplicationContextRunner runner = routeRunner.withPropertyValues("argusgate.routes[0].auth-policy=NONE");

    @Test
    void bindsUnitsAndDefaultsAndStartsAndStopsListener() {
        runner.withPropertyValues("argusgate.server.max-request-size=2KB", "argusgate.upstream.response-timeout=150ms")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    GatewayProperties props = context.getBean(GatewayProperties.class);
                    assertThat(props.getServer().getMaxRequestSize().toBytes()).isEqualTo(2048);
                    assertThat(props.getUpstream().getConnectTimeout()).isEqualTo(Duration.ofSeconds(2));
                    assertThat(props.getUpstream().getResponseTimeout()).isEqualTo(Duration.ofMillis(150));
                    assertThat(props.toCandidate().routes()).singleElement()
                            .satisfies(route -> assertThat(route.authPolicy()).isEqualTo(AuthPolicy.NONE));
                    assertThat(props.toCandidate().apiKeys()).isEmpty();
                    var snapshot = context.getBean(GatewayConfigStore.class).current();
                    assertThat(snapshot.version()).isEqualTo(1);
                    assertThat(snapshot.loadedAt()).isNotNull();
                    assertThat(snapshot.routeCount()).isEqualTo(1);
                    assertThat(snapshot.keyCount()).isZero();
                });
    }

    @ParameterizedTest
    @ValueSource(strings = {"argusgate.routes[0].path-pattern=/api/*", "argusgate.routes[0].upstream-uri=ftp://localhost",
            "argusgate.routes[0].methods[0]=BAD METHOD", "argusgate.routes[0].strip-prefix=-1",
            "argusgate.routes[0].strip-prefix=2",
            "argusgate.upstream.connect-timeout=0s", "argusgate.upstream.response-timeout=-1s",
            "argusgate.upstream.response-timeout=1ns", "argusgate.server.max-request-size=0B",
            "argusgate.server.max-request-size=3GB", "argusgate.server.port=65536",
            "argusgate.lifecycle.shutdown-timeout=500ms", "argusgate.lifecycle.shutdown-timeout=61s",
            "argusgate.lifecycle.shutdown-timeout=forever"})
    void invalidConfigurationFailsContextStartup(String property) {
        runner.withPropertyValues(property).run(context -> assertThat(context).hasFailed());
    }

    @Test
    void bindsBoundedShutdownTimeout() {
        runner.withPropertyValues("argusgate.lifecycle.shutdown-timeout=15s").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(GatewayProperties.class).getLifecycle().getShutdownTimeout())
                    .isEqualTo(Duration.ofSeconds(15));
        });
    }

    @Test
    void duplicateRouteIdsFailWithLocatableError() {
        runner.withPropertyValues("argusgate.routes[1].route-id=demo", "argusgate.routes[1].path-pattern=/other/**",
                        "argusgate.routes[1].methods[0]=GET", "argusgate.routes[1].upstream-uri=http://localhost:12345",
                        "argusgate.routes[1].auth-policy=NONE")
                .run(context -> assertThat(context).hasFailed()
                        .getFailure().hasRootCauseMessage("argusgate.routes[1].route-id must be unique"));
    }

    @Test
    void emptyRoutesFailStartup() {
        new ApplicationContextRunner().withUserConfiguration(GatewayConfiguration.class)
                .withPropertyValues("argusgate.server.port=0", "spring.main.web-application-type=none")
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasRootCauseMessage("argusgate.routes must not be empty"));
    }

    @Test
    void overlappingMethodsForSamePatternFailStartup() {
        runner.withPropertyValues("argusgate.routes[1].route-id=other", "argusgate.routes[1].path-pattern=/api/**",
                        "argusgate.routes[1].methods[0]=GET", "argusgate.routes[1].upstream-uri=http://localhost:12345",
                        "argusgate.routes[1].auth-policy=NONE")
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasRootCauseMessage("argusgate.routes[1].methods must not overlap another route with the same path-pattern"));
    }

    @Test
    void disjointMethodsForSamePatternStartSuccessfully() {
        runner.withPropertyValues("argusgate.routes[1].route-id=other", "argusgate.routes[1].path-pattern=/api/**",
                        "argusgate.routes[1].methods[0]=POST", "argusgate.routes[1].upstream-uri=http://localhost:12345",
                        "argusgate.routes[1].auth-policy=NONE")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    var snapshot = context.getBean(GatewayConfigStore.class).current();
                    assertThat(snapshot.version()).isEqualTo(1);
                    assertThat(snapshot.routeCount()).isEqualTo(2);
                    assertThat(snapshot.routes().match("GET", "/api/echo").route().routeId()).isEqualTo("demo");
                    assertThat(snapshot.routes().match("POST", "/api/echo").route().routeId()).isEqualTo("other");
                });
    }

    @Test
    void unknownAllowedRouteFailsStartupWithoutEchoingInput() {
        keyRunner().withPropertyValues("argusgate.api-keys[0].allowed-routes[0]=test-only-unknown-route")
                .run(context -> {
                    assertThat(context).hasFailed().getFailure()
                            .hasRootCauseMessage("argusgate.api-keys[0].allowed-routes must reference existing route IDs");
                    assertNoHashInCauses(context.getStartupFailure(), "test-only-unknown-route");
                });
    }

    @Test
    void candidateConversionLeavesCrossItemValidationToCompiler() {
        keyRunner().run(context -> {
            assertThat(context).hasNotFailed();
            GatewayProperties props = context.getBean(GatewayProperties.class);
            props.getApiKeys().get(0).setAllowedRoutes(List.of("test-only-unknown-route"));
            var candidate = props.toCandidate();
            assertThat(candidate.apiKeys().get(0).allowedRoutes()).containsExactly("test-only-unknown-route");
            assertThatIllegalArgumentException().isThrownBy(() ->
                    new GatewayConfigCompiler(java.time.Clock.systemUTC()).compile(candidate, 2))
                    .withMessage("argusgate.api-keys[0].allowed-routes must reference existing route IDs");
        });
    }

    @Test
    void missingAuthPolicyFailsStartup() {
        routeRunner.run(context -> assertThat(context).hasFailed().getFailure()
                .hasRootCauseMessage("argusgate.routes[0].auth-policy must be explicitly set to NONE or API_KEY"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "UNKNOWN", "api_key"})
    void invalidAuthPolicyFailsWithLocatableError(String value) {
        runner.withPropertyValues("argusgate.routes[0].auth-policy=" + value)
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasStackTraceContaining("argusgate.routes[0].auth-policy"));
    }

    @Test
    void protectedRouteWithoutKeysFailsStartup() {
        runner.withPropertyValues("argusgate.routes[0].auth-policy=API_KEY")
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasRootCauseMessage("argusgate.api-keys must not be empty when a route uses API_KEY"));
    }

    @Test
    void bindsApiKeysAndOptionalExpiryAndSupportsKeyRotationForOneOwner() {
        keyRunner().withPropertyValues("argusgate.routes[0].auth-policy=API_KEY",
                        "argusgate.api-keys[0].expires-at=2030-01-02T03:04:05Z",
                        "argusgate.api-keys[1].key-id=rotated-key", "argusgate.api-keys[1].owner=test-owner",
                        "argusgate.api-keys[1].key-hash=" + ROTATED_TEST_HASH,
                        "argusgate.api-keys[1].status=ACTIVE", "argusgate.api-keys[1].allowed-routes[0]=demo")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    GatewayProperties props = context.getBean(GatewayProperties.class);
                    assertThat(props.toCandidate().routes().get(0).authPolicy()).isEqualTo(AuthPolicy.API_KEY);
                    List<ApiKey> keys = props.toCandidate().apiKeys();
                    assertThat(keys).hasSize(2);
                    ApiKey first = keys.get(0);
                    assertThat(first.keyId()).isEqualTo("test-key");
                    assertThat(first.owner()).isEqualTo("test-owner");
                    assertThat(first.keyHash()).isEqualTo(TEST_HASH);
                    assertThat(first.status()).isEqualTo(ApiKey.Status.ACTIVE);
                    assertThat(first.expiresAt()).isEqualTo(Instant.parse("2030-01-02T03:04:05Z"));
                    assertThat(first.allowedRoutes()).isEqualTo(Set.of("demo"));
                    assertThat(keys.get(1).expiresAt()).isNull();
                    assertThat(keys.get(1).owner()).isEqualTo(first.owner());
                });
    }

    @ParameterizedTest
    @ValueSource(strings = {"ACTIVE", "DISABLED"})
    void protectedRouteAllowsAllKeysToBeExpiredOrDisabled(String status) {
        keyRunner().withPropertyValues("argusgate.routes[0].auth-policy=API_KEY",
                        "argusgate.api-keys[0].status=" + status,
                        "argusgate.api-keys[0].expires-at=2000-01-01T00:00:00Z")
                .run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    void protectedRouteAllowsDisabledKeysWithoutExpiry() {
        keyRunner().withPropertyValues("argusgate.routes[0].auth-policy=API_KEY",
                        "argusgate.api-keys[0].status=DISABLED")
                .run(context -> assertThat(context).hasNotFailed());
    }

    @ParameterizedTest
    @ValueSource(strings = {"key-id", "owner", "key-hash", "status", "allowed-routes[0]"})
    void missingRequiredKeyFieldFailsStartup(String field) {
        String missingProperty = "argusgate.api-keys[0]." + field;
        runner.withPropertyValues(Arrays.stream(KEY_PROPERTIES)
                        .filter(property -> !property.startsWith(missingProperty + "="))
                        .toArray(String[]::new))
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasStackTraceContaining("argusgate.api-keys[0]." + field.replace("[0]", "")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"key-id=", "key-id= ", "key-id=unsafe owner", "key-id=unsafe:identity",
            "owner=", "owner= ", "owner=unsafe owner", "owner=unsafe:identity",
            "key-hash=", "key-hash=abc", "key-hash=GGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGG",
            "key-hash=84A3441A2AB0AE44267EE4A2D80DF899B645F71FEC8B5D50547946FA820946CC",
            "status=", "status=UNKNOWN", "status=active", "expires-at=", "expires-at=tomorrow",
            "expires-at=2030-01-02T03:04:05", "allowed-routes=", "allowed-routes[0]=",
            "allowed-routes[1]=demo"})
    void invalidApiKeyConfigurationFailsWithLocatableError(String property) {
        String field = "argusgate.api-keys[0]." + property.substring(0, property.indexOf('='));
        keyRunner().withPropertyValues("argusgate.api-keys[0]." + property)
                .run(context -> assertThat(context).hasFailed().getFailure().hasStackTraceContaining(field));
    }

    @ParameterizedTest
    @ValueSource(strings = {"key-id", "owner"})
    void identityLengthLimitIsValidated(String field) {
        keyRunner().withPropertyValues("argusgate.api-keys[0]." + field + "=" + "a".repeat(129))
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasStackTraceContaining("argusgate.api-keys[0]." + field));
    }

    @Test
    void allowedIdentityCharactersAndMaximumLengthAreAccepted() {
        keyRunner().withPropertyValues("argusgate.api-keys[0].key-id=" + "a".repeat(125) + "._-",
                        "argusgate.api-keys[0].owner=A0._-")
                .run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    void duplicateKeyIdsFailWithLocatableError() {
        keyRunner().withPropertyValues("argusgate.api-keys[1].key-id=test-key",
                        "argusgate.api-keys[1].owner=other-owner",
                        "argusgate.api-keys[1].key-hash=" + ROTATED_TEST_HASH,
                        "argusgate.api-keys[1].status=ACTIVE", "argusgate.api-keys[1].allowed-routes[0]=demo")
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasRootCauseMessage("argusgate.api-keys[1].key-id must be unique"));
    }

    @Test
    void duplicateHashesFailWithoutEchoingHash() {
        keyRunner().withPropertyValues("argusgate.api-keys[1].key-id=other-key",
                        "argusgate.api-keys[1].owner=other-owner", "argusgate.api-keys[1].key-hash=" + TEST_HASH,
                        "argusgate.api-keys[1].status=ACTIVE", "argusgate.api-keys[1].allowed-routes[0]=demo")
                .run(context -> {
                    assertThat(context).hasFailed().getFailure()
                            .hasRootCauseMessage("argusgate.api-keys[1].key-hash must be unique");
                    assertNoHashInCauses(context.getStartupFailure(), TEST_HASH);
                });
    }

    @ParameterizedTest
    @ValueSource(strings = {"argusgate.routes[0].auth-policy", "argusgate.api-keys[0].status",
            "argusgate.api-keys[0].expires-at", "argusgate.api-keys[0].allowed-routes[0]"})
    void invalidValuesInOtherFieldsDoNotExposeHash(String field) {
        keyRunner().withPropertyValues(field + "=" + TEST_HASH).run(context -> {
            String errorField = field.endsWith(".allowed-routes[0]") ? field.replace(".allowed-routes[0]", ".allowed-routes") : field;
            assertThat(context).hasFailed().getFailure().hasStackTraceContaining(errorField);
            assertNoHashInCauses(context.getStartupFailure(), TEST_HASH);
        });
    }

    @Test
    void invalidHashIsNotEchoedInErrors() {
        String invalidHash = TEST_HASH.toUpperCase(java.util.Locale.ROOT);
        keyRunner().withPropertyValues("argusgate.api-keys[0].key-hash=" + invalidHash).run(context -> {
            assertThat(context).hasFailed().getFailure().hasStackTraceContaining("argusgate.api-keys[0].key-hash");
            assertNoHashInCauses(context.getStartupFailure(), invalidHash);
        });
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", " "})
    void nullOrBlankAllowedRouteIsRejected(String routeId) {
        keyRunner().run(context -> {
            assertThat(context).hasNotFailed();
            GatewayProperties props = context.getBean(GatewayProperties.class);
            props.getApiKeys().get(0).setAllowedRoutes(Arrays.asList(routeId));
            assertThatIllegalArgumentException().isThrownBy(() -> props.toCandidate().apiKeys())
                    .withMessage("argusgate.api-keys[0].allowed-routes[0] must not be blank");
        });
    }

    @Test
    void nullKeyListOrEntryAndNullAllowedRoutesAreRejected() {
        keyRunner().run(context -> {
            assertThat(context).hasNotFailed();
            GatewayProperties props = context.getBean(GatewayProperties.class);
            props.getApiKeys().get(0).setAllowedRoutes(null);
            assertThatIllegalArgumentException().isThrownBy(() -> props.toCandidate().apiKeys())
                    .withMessage("argusgate.api-keys[0].allowed-routes must not be empty");
            List<GatewayProperties.ApiKeyProperties> keys = new ArrayList<>();
            keys.add(null);
            props.setApiKeys(keys);
            assertThatIllegalArgumentException().isThrownBy(() -> props.toCandidate().apiKeys())
                    .withMessage("argusgate.api-keys[0] must not be null");
            props.setApiKeys(null);
            assertThatIllegalArgumentException().isThrownBy(() -> props.toCandidate().apiKeys())
                    .withMessage("argusgate.api-keys must not be null");
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "argusgate.routes[0].resilience.retry.maxAttempts=3",
            "argusgate.routes[0].resilience.retry.max_attempts=3",
            "argusgate.routes[0].resilience="
    })
    void singleValidatorEntryPointRejectsRelaxedAliasesAndEmptyObjectsInContextRunner(String property) {
        runner.withPropertyValues(property).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasStackTraceContaining("argusgate.routes[0].resilience");
        });
    }

    @Test
    void grayPropertiesApplySharedRulesWithRoutePrefixedErrors() {
        GatewayProperties.GrayProperties properties = new GatewayProperties.GrayProperties();
        properties.setBaselineVersion("v1");
        properties.setCandidateVersion("v2");
        properties.setCandidateBasisPoints(500);
        properties.setKey("HEADER");
        properties.setHeaderName("X-User-Id");
        assertThat(properties.toPolicy("argusgate.routes[0]").fallback())
                .isEqualTo(com.pppp.argusgate.model.route.GrayFallback.BASELINE);

        properties.setCandidateVersion("v1");
        assertThatIllegalArgumentException().isThrownBy(() -> properties.toPolicy("argusgate.routes[0]"))
                .withMessageContaining("argusgate.routes[0].gray.candidate-version");

        properties.setCandidateVersion("v2");
        properties.setKey("OWNER");
        assertThatIllegalArgumentException().isThrownBy(() -> properties.toPolicy("argusgate.routes[0]"))
                .withMessageContaining("argusgate.routes[0].gray.header-name is only allowed");

        properties.setKey("HEADER");
        properties.setHeaderName(null);
        assertThatIllegalArgumentException().isThrownBy(() -> properties.toPolicy("argusgate.routes[0]"))
                .withMessageContaining("argusgate.routes[0].gray.header-name must be set");

        properties.setKey("owner");
        assertThatIllegalArgumentException().isThrownBy(() -> properties.toPolicy("argusgate.routes[0]"))
                .withMessageContaining("argusgate.routes[0].gray.key");

        properties.setKey("OWNER");
        properties.setCandidateBasisPoints(null);
        assertThatIllegalArgumentException().isThrownBy(() -> properties.toPolicy("argusgate.routes[0]"))
                .withMessageContaining("argusgate.routes[0].gray.candidate-basis-points");
    }

    private ApplicationContextRunner keyRunner() {
        return runner.withPropertyValues(KEY_PROPERTIES);
    }

    private void assertNoHashInCauses(Throwable failure, String hash) {
        assertThat(failure).isNotNull();
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            assertThat(cause.toString()).doesNotContain(hash);
        }
    }
}
