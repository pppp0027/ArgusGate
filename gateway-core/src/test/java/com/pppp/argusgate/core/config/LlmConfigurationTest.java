package com.pppp.argusgate.core.config;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pppp.argusgate.core.llm.LlmExecutor;
import com.pppp.argusgate.core.llm.ProviderRegistry;
import com.pppp.argusgate.core.llm.quota.TokenQuota;
import com.pppp.argusgate.core.llm.transport.ProviderClient;
import com.pppp.argusgate.core.management.ConfigSnapshotEndpoint;
import com.pppp.argusgate.core.ratelimit.redis.RedisScriptExecutor;
import com.pppp.argusgate.core.resilience.CircuitBreakerRegistry;
import com.pppp.argusgate.model.config.GatewayConfigCapabilities;
import com.pppp.argusgate.model.config.GatewayConfigJsonCodec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.test.context.support.TestPropertySourceUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmConfigurationTest {
    private final String secret = UUID.randomUUID().toString();

    private Binder bind(String yaml) throws Exception {
        var environment = GatewayRouteYamlValidatorTest.yamlEnvironment(yaml);
        TestPropertySourceUtils.addInlinedPropertiesToEnvironment(environment, "LLM_PROVIDER_A_API_KEY=" + secret,
                "LLM_PROVIDER_B_API_KEY=" + secret, "LLM_CLIENT_KEY_SHA256=" + "0".repeat(64),
                "LLM_REDIS_HOST=localhost", "LLM_REDIS_PASSWORD=" + secret);
        GatewayRouteYamlValidator.validate(environment);
        return Binder.get(environment);
    }

    private String sample() throws Exception {
        return Files.readString(Path.of("../deploy/llm/application-llm.yml"));
    }

    @Test
    void onlyEnabledConfigurationWiresQuotaTransportAndExecutor() throws Exception {
        var runner = new ApplicationContextRunner().withUserConfiguration(LlmConfiguration.class);
        runner.run(context -> assertThat(context).doesNotHaveBean(ProviderClient.class)
                .doesNotHaveBean(TokenQuota.class).doesNotHaveBean(LlmExecutor.class));
        var binder = bind(sample());
        var providers = binder.bind("argusgate.llm", ProviderRegistry.class).get();
        var candidate = binder.bind("argusgate", GatewayProperties.class).get().toCandidate();
        var store = new GatewayConfigStore(candidate, Clock.systemUTC(),
                new GatewayConfigCapabilities(false, true, false, true, providers.ids()), null);
        runner.withPropertyValues("argusgate.llm.enabled=true")
                .withBean(Clock.class, Clock::systemUTC)
                .withBean(ProviderRegistry.class, () -> providers)
                .withBean(GatewayConfigStore.class, () -> store)
                .withBean(RedisScriptExecutor.class, () -> org.mockito.Mockito.mock(RedisScriptExecutor.class))
                .withBean(CircuitBreakerRegistry.class)
                .run(context -> assertThat(context).hasSingleBean(ProviderClient.class)
                        .hasSingleBean(TokenQuota.class).hasSingleBean(LlmExecutor.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"''", "' '", "${UNRESOLVED_PROVIDER_VALUE}", "'invalid value'"})
    void refusesBlankUnresolvedAndUnsafeCredentials(String value) throws Exception {
        var binder = bind(sample().replace("${LLM_PROVIDER_A_API_KEY}", value));
        assertThatThrownBy(() -> binder.bind("argusgate.llm", ProviderRegistry.class))
                .hasStackTraceContaining("invalid llm provider api-key");
    }

    @Test
    void deploymentExampleRoundTripsAndRejectsUnknownProviderAtomically() throws Exception {
        var binder = bind(sample());
        var providers = binder.bind("argusgate.llm", ProviderRegistry.class).get();
        var candidate = binder.bind("argusgate", GatewayProperties.class).get().toCandidate();
        assertThat(providers.toString()).doesNotContain(secret, "example.invalid");
        assertThat(providers.ids()).containsExactlyInAnyOrder("provider-a", "provider-b");
        var codec = new GatewayConfigJsonCodec();
        String document = codec.write(candidate);
        assertThat(codec.parse(document)).isEqualTo(candidate);
        var store = new GatewayConfigStore(candidate, Clock.systemUTC(),
                new GatewayConfigCapabilities(false, true, false, true, providers.ids()), null);
        var original = store.current();
        assertThatThrownBy(() -> store.update(codec.parse(document.replace("provider-b", "unknown"))))
                .hasMessageContaining(".fallback.provider");
        assertThat(store.current()).isSameAs(original);
        var snapshot = new ConfigSnapshotEndpoint(store).snapshot();
        assertThat(new ObjectMapper().writeValueAsString(snapshot)).contains("LLM", "chat-default", "provider-b",
                "model-a", "OWNER", "DAILY", "1000000", "4096", "enabled").doesNotContain(secret,
                "example.invalid", "150000", "api-key");
        assertThat(document).doesNotContain(secret, "example.invalid", "150000");
    }

    @ParameterizedTest
    @ValueSource(strings = {"1000000|'1000000'", "1000000|1.5", "true\\n              statuses|'true'\\n              statuses",
            "408, 429|408, 408", "408, 429|'408', 429", "provider: provider-a|api-key: private",
            "dimension: OWNER|dimension: owner", "name: chat-default|name: 1", "model-a|bad name"})
    void rejectsInvalidYaml(String change) throws Exception {
        String[] parts = change.split("\\|");
        String yaml = sample().replace(parts[0].replace("\\n", "\n"), parts[1].replace("\\n", "\n"));
        assertThatThrownBy(() -> bind(yaml).bind("argusgate", GatewayProperties.class).get().toCandidate())
                .hasMessageContaining("llm").hasMessageNotContaining("private");
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://user@invalid", "ftp://invalid", "https://host/?query", "http://host/#fragment"})
    void rejectsNonOriginsWithoutEchoingProviderSecrets(String url) throws Exception {
        String yaml = sample().replace("${LLM_PROVIDER_A_BASE_URL:https://primary.example.invalid}", url);
        assertThatThrownBy(() -> bind(yaml).bind("argusgate.llm", ProviderRegistry.class))
                .hasStackTraceContaining("invalid llm provider base-url")
                .satisfies(error -> {
                    var trace = new java.io.StringWriter();
                    error.printStackTrace(new java.io.PrintWriter(trace));
                    assertThat(trace.toString()).doesNotContain(secret);
                });
    }
}
