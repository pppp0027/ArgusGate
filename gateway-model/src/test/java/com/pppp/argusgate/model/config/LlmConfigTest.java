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

    @Test
    void preserves013CanonicalJsonAndSha256WhenOptionalMetadataOmitted() {
        var baseline = GatewayConfigDocument.from(codec.parse(DOCUMENT));
        var withDefaults = codec.parse(DOCUMENT.replace("\"name\":\"chat\"",
                "\"name\":\"chat\",\"display-name\":\"chat\",\"model-type\":\"chat\","
                        + "\"capabilities\":{\"input-modalities\":[\"text\"],\"output-modalities\":[\"text\"],"
                        + "\"context-window\":0,\"tool-calling\":false,\"structured-output\":[],\"web-search\":false,"
                        + "\"thinking\":{\"mode\":\"NONE\",\"supported-efforts\":[],\"default-effort\":\"none\","
                        + "\"compatible-with-tools\":true}},\"spec\":{}"));
        var normalized = GatewayConfigDocument.from(withDefaults);
        assertThat(normalized.content()).isEqualTo(baseline.content());
        assertThat(normalized.contentSha256()).isEqualTo(baseline.contentSha256());
        assertThat(baseline.content()).doesNotContain("model-type", "capabilities", "spec", "display-name");
    }

    @Test
    void supportsCatalogAndAllFourLlmEndpointTypesWithDeterministicNormalization() {
        String full = """
                {"schemaVersion":1,"routes":[
                  {"route-id":"llm-models","path-pattern":"/v1/models","methods":["GET"],
                   "auth-policy":"API_KEY","llm-catalog":true},
                  {"route-id":"llm-chat","path-pattern":"/v1/chat/completions","methods":["POST"],
                   "auth-policy":"API_KEY","max-request-size-bytes":23068672,
                   "llm":{"models":[{"name":"gpt-mini","display-name":"GPT Mini","model-type":"chat",
                    "primary":{"provider":"main","model":"gpt-mini-v1"},
                    "quota":{"dimension":"OWNER","window":"DAILY","token-limit":1000000,"max-output-tokens":8192},
                    "capabilities":{"input-modalities":["image","text"],"output-modalities":["text"],
                     "context-window":128000,"max-output-tokens":8192,"tool-calling":true,
                     "structured-output":["json_schema","json_object"],"web-search":false,
                     "thinking":{"mode":"OPTIONAL","supported-efforts":["high","low"],"default-effort":"none",
                      "compatible-with-tools":true}}}]}},
                  {"route-id":"llm-emb","path-pattern":"/v1/embeddings","methods":["POST"],
                   "auth-policy":"API_KEY","max-request-size-bytes":4194304,
                   "llm":{"models":[{"name":"emb-small","display-name":"Emb Small","model-type":"embedding",
                    "primary":{"provider":"main","model":"emb-v1"},
                    "quota":{"dimension":"OWNER","window":"DAILY","token-limit":5000000},
                    "spec":{"dimension":1536}}]}},
                  {"route-id":"llm-rerank","path-pattern":"/v1/rerank","methods":["POST"],
                   "auth-policy":"API_KEY","max-request-size-bytes":4194304,
                   "llm":{"models":[{"name":"rerank-v2","model-type":"rerank",
                    "primary":{"provider":"main","model":"rerank-v2"},
                    "quota":{"dimension":"OWNER","window":"DAILY","token-limit":5000000},
                    "spec":{"max-documents":256}}]}},
                  {"route-id":"llm-img","path-pattern":"/v1/images/generations","methods":["POST"],
                   "auth-policy":"API_KEY",
                   "llm":{"models":[{"name":"img-v1",
                    "capabilities":{"context-window":1024},
                    "model-type":"image_gen",
                    "primary":{"provider":"main","model":"img-v1"},
                    "quota":{"dimension":"OWNER","window":"DAILY","token-limit":200},
                    "spec":{"sizes":["1536x1024","1024x1024"],"qualities":["high","low"],"max-images":4}}]}}
                ],
                "api-keys":[{"key-id":"app","owner":"team","status":"ACTIVE","key-hash":"%s",
                  "allowed-routes":["llm-models","llm-chat","llm-emb","llm-rerank","llm-img"]}]}
                """.formatted("1".repeat(64));

        var candidate = codec.parse(full);
        GatewayConfigValidator.validate(candidate,
                new GatewayConfigCapabilities(false, true, false, true, Set.of("main")));
        String written = codec.write(candidate);
        var reparsed = codec.parse(written);
        assertThat(GatewayConfigDocument.from(reparsed)).isEqualTo(GatewayConfigDocument.from(candidate));
        assertThat(reparsed.routes()).containsExactlyInAnyOrderElementsOf(candidate.routes());
        assertThat(reparsed.apiKeys()).containsExactlyInAnyOrderElementsOf(candidate.apiKeys());
        assertThat(written).contains("\"llm-catalog\":true");
        assertThat(written).contains("\"input-modalities\":[\"text\",\"image\"]");
        assertThat(written).contains("\"structured-output\":[\"json_object\",\"json_schema\"]");
        assertThat(written).contains("\"supported-efforts\":[\"low\",\"high\"]");
        assertThat(written).contains("\"sizes\":[\"1024x1024\",\"1536x1024\"]");
        assertThat(written).contains("\"qualities\":[\"low\",\"high\"]");
        var imgModel = ((com.pppp.argusgate.model.route.UpstreamTarget.Llm) reparsed.routes().stream()
                .filter(r -> r.routeId().equals("llm-img")).findFirst().orElseThrow().target()).models().get(0);
        assertThat(imgModel.capabilities().outputModalities()).containsExactly("image");
        assertThat(imgModel.quota().maxOutputTokens()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "\"capabilities\":{\"thinking\":{\"mode\":\"NONE\",\"supported-efforts\":[\"low\"],\"default-effort\":\"none\"}}",
            "\"capabilities\":{\"thinking\":{\"mode\":\"NONE\",\"supported-efforts\":[],\"default-effort\":\"low\"}}",
            "\"capabilities\":{\"thinking\":{\"mode\":\"ALWAYS_ON\",\"supported-efforts\":[\"low\"],\"default-effort\":\"none\"}}",
            "\"capabilities\":{\"thinking\":{\"mode\":\"ALWAYS_ON\",\"supported-efforts\":[],\"default-effort\":\"low\"}}",
            "\"capabilities\":{\"thinking\":{\"mode\":\"OPTIONAL\",\"supported-efforts\":[\"low\"],\"default-effort\":\"high\"}}",
            "\"capabilities\":{\"thinking\":{\"mode\":\"OPTIONAL\",\"supported-efforts\":[\"low\"],\"default-effort\":\"off\"}}",
            "\"capabilities\":{\"thinking\":{\"mode\":\"OPTIONAL\",\"supported-efforts\":[\"low\",\"low\"],\"default-effort\":\"none\"}}",
            "\"capabilities\":{\"input-modalities\":[]}",
            "\"capabilities\":{\"input-modalities\":[\"audio\"]}",
            "\"capabilities\":{\"structured-output\":[\"xml\"]}",
            "\"capabilities\":{\"unknown\":true}",
            "\"spec\":{\"dimension\":1536}",
            "\"spec\":{\"max-documents\":10}",
            "\"spec\":{\"sizes\":[\"1024x1024\"]}",
            "\"spec\":{\"unknown\":1}",
            "\"display-name\":\"   \"",
            "\"model-type\":\"embedding\""
    })
    void rejectsInvalidCapabilitiesThinkingSpecAndModelTypeMismatches(String addition) {
        assertThatIllegalArgumentException().isThrownBy(() ->
                codec.parse(DOCUMENT.replace("\"quota\"", addition + ",\"quota\"")))
                .withMessageContaining("$.routes[0].llm.models[0]");
    }

    @Test
    void rejectsInvalidCatalogRoutesImageBodyLimitAndCrossRouteDuplicateModels() {
        String catalogFalse = """
                {"schemaVersion":1,"routes":[{"route-id":"m","path-pattern":"/v1/models","methods":["GET"],
                 "auth-policy":"API_KEY","llm-catalog":false}],"api-keys":[]}
                """;
        assertThatIllegalArgumentException().isThrownBy(() -> codec.parse(catalogFalse))
                .withMessageContaining("$.routes[0].llm-catalog");

        String catalogPost = catalogFalse.replace("false", "true").replace("GET", "POST");
        assertThatIllegalArgumentException().isThrownBy(() -> codec.parse(catalogPost))
                .withMessageContaining("$.routes[0].methods");

        String catalogSizeLimit = catalogFalse.replace("false", "true,\"max-request-size-bytes\":1024");
        assertThatIllegalArgumentException().isThrownBy(() -> codec.parse(catalogSizeLimit))
                .withMessageContaining("$.routes[0].max-request-size-bytes");

        String catalogDisabled = catalogFalse.replace("false", "true")
                .replace("\"api-keys\":[]", "\"api-keys\":[{\"key-id\":\"k\",\"owner\":\"o\",\"status\":\"ACTIVE\","
                        + "\"key-hash\":\"" + "2".repeat(64) + "\",\"allowed-routes\":[\"m\"]}]");
        assertThatIllegalArgumentException().isThrownBy(() -> GatewayConfigValidator.validate(
                codec.parse(catalogDisabled), new GatewayConfigCapabilities(false, true, false)))
                .withMessageContaining("llm-catalog");

        String imageWithBodyLimit = """
                {"schemaVersion":1,"routes":[{"route-id":"img","path-pattern":"/v1/images/generations",
                 "methods":["POST"],"auth-policy":"API_KEY","max-request-size-bytes":1048576,
                 "llm":{"models":[{"name":"img-1","model-type":"image_gen","primary":{"provider":"main","model":"m"},
                  "quota":{"dimension":"OWNER","window":"DAILY","token-limit":10}}]}}],
                 "api-keys":[{"key-id":"k","owner":"o","status":"ACTIVE","key-hash":"%s","allowed-routes":["img"]}]}
                """.formatted("3".repeat(64));
        assertThatIllegalArgumentException().isThrownBy(() -> codec.parse(imageWithBodyLimit))
                .withMessageContaining("max-request-size-bytes");

        String duplicateAcrossRoutes = """
                {"schemaVersion":1,"routes":[
                  {"route-id":"chat","path-pattern":"/v1/chat/completions","methods":["POST"],"auth-policy":"API_KEY",
                   "llm":{"models":[{"name":"shared-name","primary":{"provider":"main","model":"m1"},
                    "quota":{"dimension":"OWNER","window":"DAILY","token-limit":100,"max-output-tokens":50}}]}},
                  {"route-id":"emb","path-pattern":"/v1/embeddings","methods":["POST"],"auth-policy":"API_KEY",
                   "llm":{"models":[{"name":"shared-name","model-type":"embedding","primary":{"provider":"main","model":"m2"},
                    "quota":{"dimension":"OWNER","window":"DAILY","token-limit":100}}]}}
                ],
                "api-keys":[{"key-id":"k","owner":"o","status":"ACTIVE","key-hash":"%s","allowed-routes":["chat","emb"]}]}
                """.formatted("4".repeat(64));
        assertThatIllegalArgumentException().isThrownBy(() -> GatewayConfigValidator.validate(
                codec.parse(duplicateAcrossRoutes),
                new GatewayConfigCapabilities(false, true, false, true, Set.of("main"))))
                .withMessageContaining("api-keys[0].allowed-routes");
    }
}
