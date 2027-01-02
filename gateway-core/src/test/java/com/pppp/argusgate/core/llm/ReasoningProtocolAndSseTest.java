package com.pppp.argusgate.core.llm;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pppp.argusgate.core.error.GatewayErrorCode;
import com.pppp.argusgate.core.error.GatewayException;
import com.pppp.argusgate.core.llm.ProviderRegistry.EndpointPaths;
import com.pppp.argusgate.core.llm.ProviderRegistry.LlmEndpointKind;
import com.pppp.argusgate.core.llm.ProviderRegistry.Provider;
import com.pppp.argusgate.core.llm.ProviderRegistry.ProviderDialect;
import com.pppp.argusgate.core.llm.ProviderRegistry.ThinkingBudgets;
import com.pppp.argusgate.core.llm.transport.ProviderClient;
import com.pppp.argusgate.core.llm.transport.SseFrameTransform;
import com.pppp.argusgate.core.request.GatewayRequest;
import com.pppp.argusgate.model.route.LlmModel;
import com.pppp.argusgate.model.route.UpstreamTarget;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.time.Duration.ofSeconds;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ReasoningProtocolAndSseTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final LlmModel.Deployment DEPLOY = new LlmModel.Deployment("p1", "upstream-model");

    private static Provider provider(ProviderDialect dialect, Boolean reasoningHistory) {
        return new Provider("https://api.example.invalid/v1", "test-key",
                ofSeconds(1), ofSeconds(5), ofSeconds(10), ofSeconds(30),
                1_000_000L, 2_000_000L, dialect,
                new ThinkingBudgets(1024, 4096, 16384), EndpointPaths.EMPTY,
                0L, 0L, ProviderClient.MAX_RESPONSE_BYTES, reasoningHistory);
    }

    private static LlmModel model(LlmModel.Thinking thinking) {
        return new LlmModel("chat-reasoner", "Chat Reasoner", LlmModel.ModelType.CHAT, DEPLOY, null,
                LlmModel.Quota.parse("OWNER", "DAILY", 100_000L, 4096), null,
                new LlmModel.Capabilities(List.of("text"), List.of("text"), 64000, 4096,
                        true, List.of(), false, thinking),
                LlmModel.Spec.EMPTY);
    }

    private static ChatCompletions.Request parse(LlmModel model, String body) {
        return ChatCompletions.INSTANCE.parse(new GatewayRequest("POST", URI.create("/v1/chat/completions"),
                Map.of("Content-Type", List.of("application/json")), body.getBytes(UTF_8), "127.0.0.1", "trace-1"),
                new UpstreamTarget.Llm(List.of(model)));
    }

    @Test
    void translatesReasoningEffortAcrossAllSixPhase1Dialects() throws Exception {
        LlmModel optional = model(new LlmModel.Thinking(
                LlmModel.ThinkingMode.OPTIONAL, List.of("low", "medium", "high"), "none", true));
        String enabledReq = """
                {"model":"chat-reasoner","reasoning_effort":"medium",
                 "chat_template_kwargs":{"add_generation_prompt":true},
                 "messages":[
                   {"role":"user","content":"hi"},
                   {"role":"assistant","reasoning_content":"prior thought","content":"hello"},
                   {"role":"user","content":"next"}
                 ]}
                """;
        var parsedEnabled = parse(optional, enabledReq);

        // OPENAI: keeps reasoning_effort, strips reasoning_content by default
        JsonNode openai = JSON.readTree(parsedEnabled.forDeployment(DEPLOY, provider(ProviderDialect.OPENAI, null)));
        assertThat(openai.path("reasoning_effort").asText()).isEqualTo("medium");
        assertThat(openai.path("messages").get(1).has("reasoning_content")).isFalse();

        // OPENAI with supportsReasoningHistory=true preserves reasoning_content
        JsonNode openaiHistory = JSON.readTree(parsedEnabled.forDeployment(DEPLOY, provider(ProviderDialect.OPENAI, true)));
        assertThat(openaiHistory.path("messages").get(1).path("reasoning_content").asText()).isEqualTo("prior thought");

        // DEEPSEEK
        JsonNode deepseek = JSON.readTree(parsedEnabled.forDeployment(DEPLOY, provider(ProviderDialect.DEEPSEEK, null)));
        assertThat(deepseek.has("reasoning_effort")).isFalse();
        assertThat(deepseek.path("thinking").path("type").asText()).isEqualTo("enabled");
        assertThat(deepseek.path("messages").get(1).path("reasoning_content").asText()).isEqualTo("prior thought");

        // DASHSCOPE
        JsonNode dashscope = JSON.readTree(parsedEnabled.forDeployment(DEPLOY, provider(ProviderDialect.DASHSCOPE, null)));
        assertThat(dashscope.has("reasoning_effort")).isFalse();
        assertThat(dashscope.path("enable_thinking").asBoolean()).isTrue();
        assertThat(dashscope.path("thinking_budget").asInt()).isEqualTo(4096);
        assertThat(dashscope.path("messages").get(1).path("reasoning_content").asText()).isEqualTo("prior thought");

        // OPENROUTER
        JsonNode openrouter = JSON.readTree(parsedEnabled.forDeployment(DEPLOY, provider(ProviderDialect.OPENROUTER, null)));
        assertThat(openrouter.has("reasoning_effort")).isFalse();
        assertThat(openrouter.path("reasoning").path("effort").asText()).isEqualTo("medium");

        // OLLAMA
        JsonNode ollama = JSON.readTree(parsedEnabled.forDeployment(DEPLOY, provider(ProviderDialect.OLLAMA, null)));
        assertThat(ollama.has("reasoning_effort")).isFalse();
        assertThat(ollama.path("think").asBoolean()).isTrue();

        // VLLM preserves existing chat_template_kwargs keys
        JsonNode vllm = JSON.readTree(parsedEnabled.forDeployment(DEPLOY, provider(ProviderDialect.VLLM, null)));
        assertThat(vllm.has("reasoning_effort")).isFalse();
        assertThat(vllm.path("chat_template_kwargs").path("add_generation_prompt").asBoolean()).isTrue();
        assertThat(vllm.path("chat_template_kwargs").path("enable_thinking").asBoolean()).isTrue();

        // Disabled ("none") via omitted default_effort="none"
        String omittedReq = """
                {"model":"chat-reasoner","messages":[{"role":"user","content":"hi"}]}
                """;
        var parsedDisabled = parse(optional, omittedReq);
        assertThat(JSON.readTree(parsedDisabled.forDeployment(DEPLOY, provider(ProviderDialect.OPENAI, null)))
                .path("reasoning_effort").asText()).isEqualTo("none");
        assertThat(JSON.readTree(parsedDisabled.forDeployment(DEPLOY, provider(ProviderDialect.DEEPSEEK, null)))
                .path("thinking").path("type").asText()).isEqualTo("disabled");
        assertThat(JSON.readTree(parsedDisabled.forDeployment(DEPLOY, provider(ProviderDialect.DASHSCOPE, null)))
                .path("enable_thinking").asBoolean()).isFalse();
        assertThat(JSON.readTree(parsedDisabled.forDeployment(DEPLOY, provider(ProviderDialect.DASHSCOPE, null)))
                .has("thinking_budget")).isFalse();
        assertThat(JSON.readTree(parsedDisabled.forDeployment(DEPLOY, provider(ProviderDialect.OPENROUTER, null)))
                .path("reasoning").path("enabled").asBoolean()).isFalse();
        assertThat(JSON.readTree(parsedDisabled.forDeployment(DEPLOY, provider(ProviderDialect.OLLAMA, null)))
                .path("think").asBoolean()).isFalse();
        assertThat(JSON.readTree(parsedDisabled.forDeployment(DEPLOY, provider(ProviderDialect.VLLM, null)))
                .path("chat_template_kwargs").path("enable_thinking").asBoolean()).isFalse();
    }

    @Test
    void enforcesThinkingCapabilitiesAndRejectsInvalidValues() throws Exception {
        LlmModel noneModel = model(LlmModel.Thinking.NONE);
        LlmModel alwaysOnModel = model(new LlmModel.Thinking(
                LlmModel.ThinkingMode.ALWAYS_ON, List.of("medium", "high"), "medium", true));
        LlmModel optionalLowOnly = model(new LlmModel.Thinking(
                LlmModel.ThinkingMode.OPTIONAL, List.of("low"), "none", true));

        // NONE model removes reasoning_effort and adds no thinking fields
        var noneReq = parse(noneModel, """
                {"model":"chat-reasoner","reasoning_effort":"none","messages":[{"role":"user","content":"hi"}]}
                """);
        JsonNode noneDash = JSON.readTree(noneReq.forDeployment(DEPLOY, provider(ProviderDialect.DASHSCOPE, null)));
        assertThat(noneDash.has("reasoning_effort")).isFalse();
        assertThat(noneDash.has("enable_thinking")).isFalse();

        // NONE model rejects "low" with INVALID_CAPABILITY
        assertThatThrownBy(() -> parse(noneModel, """
                {"model":"chat-reasoner","reasoning_effort":"low","messages":[{"role":"user","content":"hi"}]}
                """)).isInstanceOfSatisfying(GatewayException.class,
                ex -> assertThat(ex.code()).isEqualTo(GatewayErrorCode.INVALID_CAPABILITY));

        // ALWAYS_ON rejects "none" and unsupported "low", defaults to "medium"
        assertThatThrownBy(() -> parse(alwaysOnModel, """
                {"model":"chat-reasoner","reasoning_effort":"none","messages":[{"role":"user","content":"hi"}]}
                """)).isInstanceOfSatisfying(GatewayException.class,
                ex -> assertThat(ex.code()).isEqualTo(GatewayErrorCode.INVALID_CAPABILITY));
        assertThatThrownBy(() -> parse(alwaysOnModel, """
                {"model":"chat-reasoner","reasoning_effort":"low","messages":[{"role":"user","content":"hi"}]}
                """)).isInstanceOfSatisfying(GatewayException.class,
                ex -> assertThat(ex.code()).isEqualTo(GatewayErrorCode.INVALID_CAPABILITY));
        var alwaysDefault = parse(alwaysOnModel, """
                {"model":"chat-reasoner","messages":[{"role":"user","content":"hi"}]}
                """);
        assertThat(JSON.readTree(alwaysDefault.forDeployment(DEPLOY, provider(ProviderDialect.OPENAI, null)))
                .path("reasoning_effort").asText()).isEqualTo("medium");

        // OPTIONAL rejects unsupported effort with INVALID_CAPABILITY
        assertThatThrownBy(() -> parse(optionalLowOnly, """
                {"model":"chat-reasoner","reasoning_effort":"high","messages":[{"role":"user","content":"hi"}]}
                """)).isInstanceOfSatisfying(GatewayException.class,
                ex -> assertThat(ex.code()).isEqualTo(GatewayErrorCode.INVALID_CAPABILITY));

        // Legacy "off" or wrong type returns BAD_REQUEST
        assertThatThrownBy(() -> parse(optionalLowOnly, """
                {"model":"chat-reasoner","reasoning_effort":"off","messages":[{"role":"user","content":"hi"}]}
                """)).isInstanceOfSatisfying(GatewayException.class,
                ex -> assertThat(ex.code()).isEqualTo(GatewayErrorCode.BAD_REQUEST));
        assertThatThrownBy(() -> parse(optionalLowOnly, """
                {"model":"chat-reasoner","reasoning_effort":1,"messages":[{"role":"user","content":"hi"}]}
                """)).isInstanceOfSatisfying(GatewayException.class,
                ex -> assertThat(ex.code()).isEqualTo(GatewayErrorCode.BAD_REQUEST));
    }

    @ParameterizedTest
    @EnumSource(value = ProviderDialect.class, names = {"OPENAI", "DEEPSEEK", "DASHSCOPE", "OLLAMA", "VLLM"})
    void nativeDialectsUseIdentityZeroOverheadSseTransform(ProviderDialect dialect) {
        assertThat(SseEventNormalizer.forDialect(dialect)).isSameAs(SseFrameTransform.IDENTITY);
    }

    @Test
    void normalizesOpenRouterReasoningInBlockingAndSseResponses() throws Exception {
        String blocking = """
                {"model":"upstream","choices":[{"message":{"role":"assistant","reasoning":"step 1","content":"ok"}}],
                 "usage":{"prompt_tokens":10,"completion_tokens":20,"total_tokens":30,
                  "completion_tokens_details":{"reasoning_tokens":12}}}
                """;
        var answer = ChatCompletions.answer(blocking.getBytes(UTF_8), "chat-reasoner");
        JsonNode out = JSON.readTree(answer.body());
        assertThat(out.path("model").asText()).isEqualTo("chat-reasoner");
        assertThat(out.path("choices").get(0).path("message").path("reasoning_content").asText()).isEqualTo("step 1");
        assertThat(out.path("choices").get(0).path("message").has("reasoning")).isFalse();
        assertThat(answer.usage().reasoning()).isEqualTo(12L);

        var transform = SseEventNormalizer.forDialect(ProviderDialect.OPENROUTER);
        byte[] contentFrame = "data: {\"choices\":[{\"delta\":{\"content\":\"hi\"}}]}\n\n".getBytes(UTF_8);
        assertThat(transform.apply(contentFrame, "{\"choices\":[{\"delta\":{\"content\":\"hi\"}}]}"))
                .isSameAs(contentFrame);

        String reasoningPayload = "{\"choices\":[{\"delta\":{\"reasoning\":\"thinking...\"}}]}";
        byte[] reasoningFrame = ("data: " + reasoningPayload + "\n\n").getBytes(UTF_8);
        String rewritten = new String(transform.apply(reasoningFrame, reasoningPayload), UTF_8);
        assertThat(rewritten).startsWith("data: ").endsWith("\n\n")
                .contains("\"reasoning_content\":\"thinking...\"")
                .doesNotContain("\"reasoning\":");
    }

    @Test
    void reasoningTokensNeverDoubleBillsAndHandlesFallbackAndInvalidValues() throws Exception {
        TokenUsage usage = TokenUsage.read(JSON.readTree("""
                {"prompt_tokens":100,"completion_tokens":500,"total_tokens":600,
                 "completion_tokens_details":{"reasoning_tokens":350}}
                """));
        assertThat(usage.prompt()).isEqualTo(100);
        assertThat(usage.completion()).isEqualTo(500);
        assertThat(usage.reasoning()).isEqualTo(350);
        assertThat(usage.total()).isEqualTo(600);
        assertThat(usage.inconsistent()).isFalse();
        // 100 * 1_000_000 / 1_000_000 + 500 * 2_000_000 / 1_000_000 = 1100 (NEVER includes +350!)
        assertThat(usage.cost(1_000_000L, 2_000_000L)).isEqualTo(new TokenUsage.Cost(1100L, false));

        TokenUsage fallbackDetails = TokenUsage.read(JSON.readTree("""
                {"prompt_tokens":10,"completion_tokens":20,"total_tokens":30,
                 "output_tokens_details":{"reasoning_tokens":8}}
                """));
        assertThat(fallbackDetails.reasoning()).isEqualTo(8);
        assertThat(fallbackDetails.inconsistent()).isFalse();

        TokenUsage negativeReasoning = TokenUsage.read(JSON.readTree("""
                {"prompt_tokens":10,"completion_tokens":20,"total_tokens":30,
                 "completion_tokens_details":{"reasoning_tokens":-5}}
                """));
        assertThat(negativeReasoning).isNotNull();
        assertThat(negativeReasoning.reasoning()).isZero();
        assertThat(negativeReasoning.inconsistent()).isTrue();

        TokenUsage exceedsCompletion = TokenUsage.read(JSON.readTree("""
                {"prompt_tokens":10,"completion_tokens":20,"total_tokens":30,
                 "completion_tokens_details":{"reasoning_tokens":25}}
                """));
        assertThat(exceedsCompletion.inconsistent()).isTrue();
        assertThat(exceedsCompletion.total()).isEqualTo(30);
    }

    @Test
    void providerEndpointDeduplicatesV1AndValidatesNewSettings() {
        Provider withV1 = provider(ProviderDialect.OPENAI, null);
        assertThat(withV1.endpoint(LlmEndpointKind.CHAT))
                .isEqualTo(URI.create("https://api.example.invalid/v1/chat/completions"));
        assertThat(withV1.endpoint(LlmEndpointKind.EMBEDDING))
                .isEqualTo(URI.create("https://api.example.invalid/v1/embeddings"));
        assertThat(withV1.endpoint(LlmEndpointKind.RERANK))
                .isEqualTo(URI.create("https://api.example.invalid/v1/rerank"));
        assertThat(withV1.endpoint(LlmEndpointKind.IMAGE_GEN))
                .isEqualTo(URI.create("https://api.example.invalid/v1/images/generations"));

        Provider dashscope = new Provider("https://dashscope.example.invalid", "k",
                ofSeconds(1), ofSeconds(5), ofSeconds(10), ofSeconds(30), 0L, 0L,
                ProviderDialect.DASHSCOPE, ThinkingBudgets.DEFAULT, EndpointPaths.EMPTY,
                0L, 1000L, ProviderClient.MAX_RESPONSE_BYTES, null);
        assertThat(dashscope.endpoint(LlmEndpointKind.RERANK))
                .isEqualTo(URI.create("https://dashscope.example.invalid/api/v1/services/rerank/text-rerank/text-rerank"));

        assertThatIllegalArgumentException().isThrownBy(() -> new ProviderRegistry(true, Map.of("bad",
                new Provider("https://api.example.invalid", "k", ofSeconds(1), ofSeconds(5), ofSeconds(10),
                        ofSeconds(30), 0L, 0L, ProviderDialect.OPENAI, new ThinkingBudgets(4096, 1024, 8192),
                        EndpointPaths.EMPTY, 0L, 0L, ProviderClient.MAX_RESPONSE_BYTES, null))));

        assertThatIllegalArgumentException().isThrownBy(() -> new ProviderRegistry(true, Map.of("bad",
                new Provider("https://api.example.invalid", "k", ofSeconds(1), ofSeconds(5), ofSeconds(10),
                        ofSeconds(30), 0L, 0L, ProviderDialect.OPENAI, ThinkingBudgets.DEFAULT,
                        EndpointPaths.EMPTY, 0L, 0L, 33_554_433, null))));
    }
}
