package com.pppp.argusgate.core.llm;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Validated provider counters. The two priced components take precedence over a reported total.
 * In OpenAI/DeepSeek/DashScope/OpenRouter specifications, {@code completion_tokens} already
 * includes {@code reasoning_tokens}, so {@link #total()} and {@link #cost(long, long)} NEVER add
 * {@code reasoning} a second time.
 */
record TokenUsage(long prompt, long completion, long reasoning, boolean inconsistent) {
    private static final long MILLION = 1_000_000;

    TokenUsage(long prompt, long completion, boolean inconsistent) {
        this(prompt, completion, 0L, inconsistent);
    }

    static TokenUsage read(JsonNode usage) {
        if (usage == null || !usage.isObject()) {
            return null;
        }
        long prompt = count(usage.path("prompt_tokens"));
        long completion = count(usage.path("completion_tokens"));
        long total = count(usage.path("total_tokens"));
        if (prompt < 0 || completion < 0 || total < 0 || prompt > Long.MAX_VALUE - completion) {
            return null;
        }
        boolean mismatch = prompt + completion != total;
        long reasoning = 0L;
        JsonNode reasoningNode = reasoningNode(usage);
        if (reasoningNode != null && !reasoningNode.isNull()) {
            long parsed = count(reasoningNode);
            if (parsed < 0) {
                mismatch = true;
            } else {
                reasoning = parsed;
                if (reasoning > completion) {
                    mismatch = true;
                }
            }
        }
        return new TokenUsage(prompt, completion, reasoning, mismatch);
    }

    /** Reads prompt/total usage for prompt-only endpoints such as embeddings. */
    static TokenUsage readPromptOnly(JsonNode usage) {
        if (usage == null || !usage.isObject()) {
            return null;
        }
        long prompt = count(usage.path("prompt_tokens"));
        long total = count(usage.path("total_tokens"));
        if (prompt < 0) {
            if (total < 0) {
                return null;
            }
            return new TokenUsage(total, 0L, 0L, false);
        }
        boolean mismatch = total >= 0 && prompt != total;
        return new TokenUsage(prompt, 0L, 0L, mismatch);
    }

    /** Reads total/prompt usage for endpoints such as rerank that report total_tokens. */
    static TokenUsage readTotalOnly(JsonNode usage) {
        if (usage == null || !usage.isObject()) {
            return null;
        }
        long total = count(usage.path("total_tokens"));
        if (total >= 0) {
            return new TokenUsage(total, 0L, 0L, false);
        }
        long prompt = count(usage.path("prompt_tokens"));
        return prompt >= 0 ? new TokenUsage(prompt, 0L, 0L, false) : null;
    }

    static TokenUsage units(long count) {
        return new TokenUsage(count, 0L, 0L, false);
    }

    private static JsonNode reasoningNode(JsonNode usage) {
        JsonNode completionDetails = usage.get("completion_tokens_details");
        if (completionDetails != null && completionDetails.isObject()
                && completionDetails.has("reasoning_tokens")) {
            return completionDetails.get("reasoning_tokens");
        }
        JsonNode outputDetails = usage.get("output_tokens_details");
        if (outputDetails != null && outputDetails.isObject()
                && outputDetails.has("reasoning_tokens")) {
            return outputDetails.get("reasoning_tokens");
        }
        return null;
    }

    private static long count(JsonNode node) {
        return node.isIntegralNumber() && node.canConvertToLong() ? node.longValue() : -1;
    }

    long total() { return prompt + completion; }

    record Cost(long microunits, boolean overflow) { }

    Cost cost(long inputPrice, long outputPrice) {
        try {
            return new Cost(Math.addExact(price(prompt, inputPrice), price(completion, outputPrice)), false);
        } catch (ArithmeticException overflow) {
            return new Cost(Long.MAX_VALUE, true);
        }
    }

    static Cost fixedCost(long microunits) {
        return new Cost(Math.max(0L, microunits), false);
    }

    static Cost unitCost(long units, long microunitsPerUnit) {
        try {
            return new Cost(Math.multiplyExact(units, microunitsPerUnit), false);
        } catch (ArithmeticException overflow) {
            return new Cost(Long.MAX_VALUE, true);
        }
    }

    private static long price(long tokens, long rate) {
        long product = Math.multiplyExact(tokens, rate);
        return product / MILLION + (product % MILLION == 0 ? 0 : 1);
    }
}
