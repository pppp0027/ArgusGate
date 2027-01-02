package com.pppp.argusgate.core.llm.transport;

/**
 * Per-frame SSE transformer. Dialects already emitting standard {@code delta.reasoning_content}
 * use {@link #IDENTITY} so {@link ProviderExchange} forwards raw bytes with zero JSON overhead.
 */
@FunctionalInterface
public interface SseFrameTransform {

    SseFrameTransform IDENTITY = (rawFrame, payload) -> rawFrame;

    byte[] apply(byte[] rawFrame, String payload);
}
