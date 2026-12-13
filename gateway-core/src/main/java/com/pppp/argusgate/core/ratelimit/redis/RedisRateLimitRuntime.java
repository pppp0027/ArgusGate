package com.pppp.argusgate.core.ratelimit.redis;

import com.pppp.argusgate.core.ratelimit.RateLimitChecker;
import org.springframework.context.SmartLifecycle;

/**
 * Starts Redis connectivity before Netty (lower phase) and stops it after Netty, so no new
 * request can observe a closing limiter or recreate a client.
 */
public final class RedisRateLimitRuntime implements SmartLifecycle, AutoCloseable {

    private final RedisScriptExecutor executor;
    private final RedisTokenBucketRateLimiter limiter;
    private volatile boolean running;
    private boolean closed;

    public RedisRateLimitRuntime(RedisScriptExecutor executor, RedisTokenBucketRateLimiter limiter) {
        this.executor = executor;
        this.limiter = limiter;
    }

    /** This runtime retains exclusive ownership of startup and shutdown. */
    public RedisScriptExecutor executor() {
        return executor;
    }

    public RateLimitChecker checker() {
        return limiter;
    }

    @Override
    public synchronized void start() {
        if (running) {
            return;
        }
        if (closed) {
            throw new IllegalStateException("Redis rate limit runtime is closed");
        }
        try {
            executor.start();
            limiter.activate();
            running = true;
        } catch (RuntimeException exception) {
            close();
            throw new IllegalStateException("Redis rate limit startup failed", exception);
        }
    }

    @Override
    public void stop() {
        close();
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        return Integer.MAX_VALUE - 200;
    }

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        running = false;
        limiter.close();
        executor.close();
    }
}
