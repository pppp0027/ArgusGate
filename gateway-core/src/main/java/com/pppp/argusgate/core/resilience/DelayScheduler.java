package com.pppp.argusgate.core.resilience;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;

/**
 * Injectable delay boundary. A failed future means retry scheduling is unavailable; a cancelled
 * future means the logical request was cancelled.
 */
public interface DelayScheduler extends AutoCloseable {

    CompletableFuture<Void> schedule(Duration delay);

    @Override
    void close();
}
