package com.pppp.argusgate.core.ratelimit.redis;

import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Narrow execution boundary over Redis scripts. Production uses Lettuce; tests substitute a
 * deterministic executor so neither the filter nor the limiter needs a real Redis.
 */
public interface RedisScriptExecutor extends AutoCloseable {

    /** Establishes the connection and fails startup when the server cannot be reached or authenticated. */
    void start();

    CompletableFuture<String> loadScript(String script);

    CompletableFuture<Object> evalSha(String digest, String key, List<String> arguments);

    /** Executes an atomic operation with all its keys explicitly declared to Redis. */
    default CompletableFuture<Object> eval(String script, List<String> keys, List<String> arguments) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException("Redis EVAL unavailable"));
    }

    boolean isClosed();

    @Override
    void close();
}
