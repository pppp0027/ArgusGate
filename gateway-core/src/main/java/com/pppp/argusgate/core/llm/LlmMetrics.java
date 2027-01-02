package com.pppp.argusgate.core.llm;

/** A handle is pinned to one model registration, even when the name is later re-used. */
public interface LlmMetrics {
    Handle model(long configVersion, String route, String model);

    interface Handle {
        Handle NOOP = new Handle() { };
        default void streamOpened() { }
        default void quotaFailure(String phase) { }
        default void completed(Result result) { }
    }

    record Result(String endpoint, String deployment, boolean stream, String outcome, String streamResult,
                  String quota, String failoverReason, boolean usageUnknown, boolean conservative,
                  boolean inconsistent, boolean overflow, Long prompt, Long completion, Long reasoning,
                  Long cost, long firstByteNanos, long durationNanos) {

        String logFields(String model) {
            return " llmModel=" + model + " llmDeployment=" + deployment + " llmStream=" + stream
                    + " promptTokens=" + number(prompt) + " completionTokens=" + number(completion)
                    + " totalTokens=" + (prompt == null ? "-" : Long.toString(prompt + completion))
                    + " costMicrounits=" + number(cost) + " quotaResult=" + quota
                    + " failover=" + (failoverReason != null) + " streamResult=" + streamResult
                    + " usage_unknown=" + usageUnknown + " usageMismatch=" + inconsistent
                    + " costOverflow=" + overflow
                    + " llmEndpoint=" + (endpoint == null ? "chat" : endpoint)
                    + " reasoningTokens=" + number(reasoning);
        }

        private String number(Long value) { return value == null ? "-" : value.toString(); }
    }
}
