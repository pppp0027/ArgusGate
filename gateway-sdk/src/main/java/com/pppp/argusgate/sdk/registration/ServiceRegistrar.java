package com.pppp.argusgate.sdk.registration;

import java.util.List;
import java.util.concurrent.CompletionStage;

/** Registers one compiled endpoint plan and closes it exactly once, including any in-flight call. */
public interface ServiceRegistrar extends AutoCloseable {
    void register(List<ServiceEndpoint> endpoints);

    /** Completion means all cleanup calls have returned, not that remote removal succeeded. */
    CompletionStage<Void> closeAsync();

    @Override
    default void close() {
        closeAsync().toCompletableFuture().join();
    }
}
