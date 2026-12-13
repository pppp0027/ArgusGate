package com.pppp.argusgate.model.config;

import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class LlmConfigTest {
    private static final String MODEL = """
            {"name":"chat","primary":{"provider":"main","model":"real"},
             "quota":{"dimension":"OWNER","window":"DAILY","token-limit":1000000000000,"max-output-tokens":50}}
            """.strip();
    private static final String DOCUMENT = """
            {"schemaVersion":1,"routes":[{"route-id":"chat","path-pattern":"/v1/chat/completions",
             "auth-policy":"API_KEY","methods":["POST"],"llm":{"models":[%s]}}],
             "api-keys":[{"key-id":"test","owner":"user","status":"ACTIVE","key-hash":"%s","allowed-routes":["chat"]}]}
            """.formatted(MODEL, "0".repeat(64));
    private final GatewayConfigJsonCodec codec = new GatewayConfigJsonCodec();

    @Test
    void normalizesOrderDefaultsAndStatuses() {
        var original = GatewayConfigDocument.from(codec.parse(DOCUMENT));
        var explicit = DOCUMENT.replace("\"name\":\"chat\"", """
                "failover":{"enabled":false, "statuses":[]}, "name":"chat"
                """);
        assertThat(GatewayConfigDocument.from(codec.parse(explicit))).isEqualTo(original);
        String unordered = DOCUMENT.replace("\"quota\"", "\"failover\":{\"statuses\":[503,408,429]},\"quota\"");
        assertThat(codec.write(codec.parse(unordered))).contains("\"statuses\":[408,429,503]");
        assertThatIllegalArgumentException().isThrownBy(() -> codec.parse(DOCUMENT.replace(MODEL, MODEL + "," + MODEL)))
                .withMessageContaining("llm.models[1].name");
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"name\":\"again\"", "\"api-key\":\"do-not-echo\"", "\"failover\":{\"enabled\":true}",
            "\"failover\":{\"statuses\":[429,429]}", "\"failover\":{\"statuses\":[302]}",
            "\"failover\":{\"statuses\":[401]}", "\"failover\":{\"statuses\":[200]}",
            "\"failover\":{\"statuses\":[\"503\"]}", "\"failover\":{\"enabled\":\"false\"}",
            "\"fallback\":{\"model\":\"real\",\"provider\":\"main\"}", "\"fallback\":{\"model\":\"x\"}"})
    void rejectsInvalidNestedFieldsWithSafePath(String field) {
        assertThatIllegalArgumentException().isThrownBy(() ->
                codec.parse(DOCUMENT.replace("\"quota\"", field + ",\"quota\"")))
                .withMessageContaining("$.routes[0].llm.models[0]").withMessageNotContaining("do-not-echo");
    }

    @ParameterizedTest
    @ValueSource(strings = {"main|bad/id", "real|bad model", "OWNER|API_KEY", "DAILY|WEEKLY",
            "1000000000000|1000000000001", "1000000000000|0", ":50|:0", ":50|:1.2", "POST|GET",
            "API_KEY|NONE", "completions|**", "\"llm\"|\"upstream-uri\":\"lb://svc\",\"llm\"",
            "\"llm\"|\"strip-prefix\":1,\"llm\"", "\"llm\"|\"gray\":{\"baseline-version\":\"v1\",\"candidate-version\":\"v2\",\"candidate-basis-points\":10,\"key\":\"OWNER\"},\"llm\"",
            "\"llm\"|\"dubbo\":{\"service\":\"demo\",\"interface\":\"demo.Api\",\"method\":\"run\",\"parameter-types\":[]},\"llm\""})
    void enforcesRouteAndModelBoundaries(String change) {
        String[] parts = change.split("\\|");
        assertThatIllegalArgumentException().isThrownBy(() -> codec.parse(DOCUMENT.replace(parts[0], parts[1])))
                .withMessageContaining("$.routes[0]");
    }

    @Test
    void requiresExplicitCapabilitiesAndProviderRegistration() {
        var candidate = codec.parse(DOCUMENT);
        GatewayConfigValidator.validate(candidate, new GatewayConfigCapabilities(false, true, false, true, Set.of("main")));
        assertThatIllegalArgumentException().isThrownBy(() -> GatewayConfigValidator.validate(candidate,
                new GatewayConfigCapabilities(false, true, false))).withMessageContaining("llm");
        assertThatIllegalArgumentException().isThrownBy(() -> GatewayConfigValidator.validate(candidate,
                new GatewayConfigCapabilities(false, true, false, true, Set.of("other"))))
                .withMessageContaining(".primary.provider");
        assertThatIllegalArgumentException().isThrownBy(() ->
                new GatewayConfigCapabilities(false, false, false, true, Set.of("main"))).withMessageContaining("Redis");
    }
}
