package com.pppp.argusgate.core.llm;

import java.nio.charset.StandardCharsets;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.pppp.argusgate.core.llm.transport.SseFrameTransform;

/**
 * Pure SSE delta normalizer. Dialects that natively emit {@code delta.reasoning_content} receive
 * {@link SseFrameTransform#IDENTITY} for zero-allocation raw byte passthrough; dialects emitting
 * {@code delta.reasoning} (such as OpenRouter) rewrite only frames containing a reasoning field.
 */
final class SseEventNormalizer {

    private static final SseFrameTransform REASONING_FIELD_REWRITER = SseEventNormalizer::normalizeReasoningDelta;

    private SseEventNormalizer() { }

    static SseFrameTransform forDialect(ProviderRegistry.ProviderDialect dialect) {
        return dialect == ProviderRegistry.ProviderDialect.OPENROUTER
                ? REASONING_FIELD_REWRITER : SseFrameTransform.IDENTITY;
    }

    static byte[] normalizeReasoningDelta(byte[] rawFrame, String payload) {
        if (payload == null || payload.isBlank() || "[DONE]".equals(payload.strip())
                || !payload.contains("\"reasoning\"")) {
            return rawFrame;
        }
        JsonNode parsed = LlmJson.readTreeQuietly(payload);
        if (!(parsed instanceof ObjectNode root)) {
            return rawFrame;
        }
        JsonNode choices = root.get("choices");
        if (choices == null || !choices.isArray()) {
            return rawFrame;
        }
        boolean modified = false;
        for (JsonNode choice : choices) {
            if (choice != null && choice.get("delta") instanceof ObjectNode delta) {
                JsonNode existing = delta.get("reasoning_content");
                boolean hasReasoningContent = existing != null && existing.isTextual()
                        && !existing.textValue().isEmpty();
                if (!hasReasoningContent && delta.path("reasoning").isTextual()) {
                    delta.put("reasoning_content", delta.get("reasoning").textValue());
                    delta.remove("reasoning");
                    modified = true;
                }
            }
        }
        if (!modified) {
            return rawFrame;
        }
        try {
            String json = LlmJson.MAPPER.writeValueAsString(root);
            return ("data: " + json + "\n\n").getBytes(StandardCharsets.UTF_8);
        } catch (Exception ignored) {
            return rawFrame;
        }
    }
}
