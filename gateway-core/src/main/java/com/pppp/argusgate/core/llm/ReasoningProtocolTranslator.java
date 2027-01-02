package com.pppp.argusgate.core.llm;

import java.util.Set;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.pppp.argusgate.core.error.GatewayErrorCode;
import com.pppp.argusgate.core.error.GatewayException;
import com.pppp.argusgate.model.route.LlmModel;

/**
 * Pure stateless translator for unified {@code reasoning_effort}, multi-turn
 * {@code messages[].reasoning_content}, and blocking response {@code message.reasoning} fields
 * across Phase 1 provider dialects.
 */
final class ReasoningProtocolTranslator {

    private static final Set<String> VALID_EFFORTS = Set.of("none", "low", "medium", "high");

    private ReasoningProtocolTranslator() { }

    /**
     * Validates the optional request {@code reasoning_effort} against the model's declared
     * {@link LlmModel.Thinking} contract and resolves the effective effort
     * ({@code "none"}, {@code "low"}, {@code "medium"}, or {@code "high"}).
     */
    static String resolveEffort(LlmModel model, JsonNode effortNode) {
        String requested = null;
        if (effortNode != null && !effortNode.isMissingNode()) {
            if (!effortNode.isTextual() || !VALID_EFFORTS.contains(effortNode.textValue())) {
                throw new GatewayException(GatewayErrorCode.BAD_REQUEST);
            }
            requested = effortNode.textValue();
        }
        LlmModel.Thinking thinking = model.capabilities().thinking();
        return switch (thinking.mode()) {
            case NONE -> {
                if (requested != null && !"none".equals(requested)) {
                    throw new GatewayException(GatewayErrorCode.INVALID_CAPABILITY);
                }
                yield "none";
            }
            case ALWAYS_ON -> {
                if (requested == null) {
                    yield thinking.defaultEffort();
                }
                if ("none".equals(requested) || !thinking.supportedEfforts().contains(requested)) {
                    throw new GatewayException(GatewayErrorCode.INVALID_CAPABILITY);
                }
                yield requested;
            }
            case OPTIONAL -> {
                if (requested == null) {
                    yield thinking.defaultEffort();
                }
                if ("none".equals(requested)) {
                    yield "none";
                }
                if (!thinking.supportedEfforts().contains(requested)) {
                    throw new GatewayException(GatewayErrorCode.INVALID_CAPABILITY);
                }
                yield requested;
            }
        };
    }

    /**
     * Rewrites a deep-copied Chat Completions request body for one concrete deployment provider,
     * allowing heterogeneous primary-to-fallback failover to translate independently per dialect.
     */
    static void translateRequest(ObjectNode body, ProviderRegistry.Provider provider,
                                 LlmModel model, String effectiveEffort) {
        if (!provider.effectiveSupportsReasoningHistory()) {
            JsonNode messages = body.get("messages");
            if (messages != null && messages.isArray()) {
                for (JsonNode message : messages) {
                    if (message instanceof ObjectNode object) {
                        object.remove("reasoning_content");
                    }
                }
            }
        }
        LlmModel.ThinkingMode mode = model.capabilities().thinking().mode();
        boolean thinkingSupported = mode != LlmModel.ThinkingMode.NONE;
        boolean enabled = !"none".equals(effectiveEffort);

        switch (provider.dialect()) {
            case OPENAI -> {
                if (!thinkingSupported) {
                    body.remove("reasoning_effort");
                } else {
                    body.put("reasoning_effort", effectiveEffort);
                }
            }
            case DEEPSEEK -> {
                body.remove("reasoning_effort");
                if (thinkingSupported) {
                    body.putObject("thinking").put("type", enabled ? "enabled" : "disabled");
                }
            }
            case DASHSCOPE -> {
                body.remove("reasoning_effort");
                if (thinkingSupported) {
                    body.put("enable_thinking", enabled);
                    if (enabled) {
                        body.put("thinking_budget", provider.thinkingBudgets().forEffort(effectiveEffort));
                    }
                }
            }
            case OPENROUTER -> {
                body.remove("reasoning_effort");
                if (thinkingSupported) {
                    if (enabled) {
                        body.putObject("reasoning").put("effort", effectiveEffort);
                    } else {
                        body.putObject("reasoning").put("enabled", false);
                    }
                }
            }
            case OLLAMA -> {
                body.remove("reasoning_effort");
                if (thinkingSupported) {
                    body.put("think", enabled);
                }
            }
            case VLLM -> {
                body.remove("reasoning_effort");
                if (thinkingSupported) {
                    ObjectNode kwargs = body.get("chat_template_kwargs") instanceof ObjectNode existing
                            ? existing : body.putObject("chat_template_kwargs");
                    kwargs.put("enable_thinking", enabled);
                }
            }
        }
    }

    /** Normalizes non-standard blocking {@code choices[].message.reasoning} into {@code reasoning_content}. */
    static void normalizeBlockingResponse(ObjectNode response) {
        JsonNode choices = response.get("choices");
        if (choices == null || !choices.isArray()) {
            return;
        }
        for (JsonNode choice : choices) {
            if (choice != null && choice.get("message") instanceof ObjectNode message) {
                JsonNode existing = message.get("reasoning_content");
                boolean hasReasoningContent = existing != null && existing.isTextual()
                        && !existing.textValue().isEmpty();
                if (!hasReasoningContent && message.path("reasoning").isTextual()) {
                    message.put("reasoning_content", message.get("reasoning").textValue());
                    message.remove("reasoning");
                }
            }
        }
    }
}
