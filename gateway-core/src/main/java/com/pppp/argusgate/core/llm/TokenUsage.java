package com.pppp.argusgate.core.llm;

import com.fasterxml.jackson.databind.JsonNode;

/** Validated provider counters. The two priced components take precedence over a reported total. */
record TokenUsage(long prompt, long completion, boolean inconsistent) {
    private static final long MILLION = 1_000_000;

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
        return new TokenUsage(prompt, completion, prompt + completion != total);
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

    private static long price(long tokens, long rate) {
        long product = Math.multiplyExact(tokens, rate);
        return product / MILLION + (product % MILLION == 0 ? 0 : 1);
    }
}
