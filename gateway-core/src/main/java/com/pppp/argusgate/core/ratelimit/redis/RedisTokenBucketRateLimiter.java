package com.pppp.argusgate.core.ratelimit.redis;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

import com.pppp.argusgate.core.ratelimit.RateLimitBucketKey;
import com.pppp.argusgate.core.ratelimit.RateLimitChecker;
import com.pppp.argusgate.core.ratelimit.RateLimitDecision;
import com.pppp.argusgate.core.ratelimit.RateLimitUnavailableException;
import com.pppp.argusgate.model.route.RateLimitPolicy;

/**
 * Owns the script digest, the in-flight bound, command deadline and NOSCRIPT reload. A
 * timeout is deliberately not retried: the script may already have consumed a token.
 */
public final class RedisTokenBucketRateLimiter implements RateLimitChecker, AutoCloseable {

    private static final Pattern DIGEST = Pattern.compile("[0-9a-f]{40}");

    private final RedisScriptExecutor executor;
    private final TokenBucketScript script;
    private final Duration commandTimeout;
    private final int maxInFlight;
    private final AtomicInteger inFlight = new AtomicInteger();
    private final Set<CompletableFuture<?>> pending = ConcurrentHashMap.newKeySet();
    private final AtomicReference<String> digest = new AtomicReference<>();
    private volatile boolean closed;

    public RedisTokenBucketRateLimiter(RedisScriptExecutor executor, TokenBucketScript script,
                                       Duration commandTimeout, int maxInFlight) {
        this.executor = executor;
        this.script = script;
        this.commandTimeout = commandTimeout;
        this.maxInFlight = maxInFlight;
    }

    public synchronized void activate() {
        if (closed) {
            throw new IllegalStateException("rate limiter is closed");
        }
        CompletableFuture<String> load = executor.loadScript(script.body());
        if (load == null) {
            throw new IllegalStateException("Redis rate limit script load returned no future");
        }
        String loaded;
        try {
            loaded = load.get(commandTimeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            load.cancel(true);
            throw new IllegalStateException("Redis rate limit script load interrupted");
        } catch (Exception exception) {
            load.cancel(true);
            throw new IllegalStateException("Redis rate limit script load failed");
        }
        if (loaded == null || !DIGEST.matcher(loaded).matches()) {
            throw new IllegalStateException("Redis rate limit script load returned an invalid digest");
        }
        digest.set(loaded);
    }

    @Override
    public CompletableFuture<RateLimitDecision> check(String routeId, RateLimitPolicy policy,
                                                      String dimensionValue) {
        if (closed) {
            return failed(new RateLimitUnavailableException("rate limiter is closed"));
        }
        String sha = digest.get();
        if (sha == null) {
            return failed(new RateLimitUnavailableException("rate limiter is not ready"));
        }
        int current = inFlight.incrementAndGet();
        if (current > maxInFlight) {
            inFlight.decrementAndGet();
            return failed(new RateLimitUnavailableException("rate limit concurrency limit reached"));
        }
        String key;
        try {
            key = RateLimitBucketKey.from(routeId, policy.dimension(), dimensionValue);
        } catch (RuntimeException exception) {
            inFlight.decrementAndGet();
            return failed(exception);
        }
        List<String> arguments = List.of(
                Integer.toString(policy.capacity()),
                Integer.toString(policy.refillTokens()),
                Long.toString(policy.refillPeriodMillis()));

        CompletableFuture<RateLimitDecision> result = new CompletableFuture<>();
        AtomicReference<CompletableFuture<?>> source = new AtomicReference<>();
        pending.add(result);
        result.whenComplete((decision, error) -> {
            pending.remove(result);
            inFlight.decrementAndGet();
            if (result.isCancelled()) {
                CompletableFuture<?> active = source.get();
                if (active != null) {
                    active.cancel(true);
                }
            }
        });
        result.orTimeout(commandTimeout.toMillis(), TimeUnit.MILLISECONDS);

        CompletableFuture<Object> raw = new CompletableFuture<>();
        raw.whenComplete((value, error) -> {
            if (error != null) {
                result.completeExceptionally(new RateLimitUnavailableException("rate limit check failed", error));
                return;
            }
            try {
                result.complete(parse(value, policy));
            } catch (RuntimeException exception) {
                result.completeExceptionally(exception);
            }
        });
        runAttempt(sha, key, arguments, false, raw, source, result);
        return result;
    }

    private void runAttempt(String sha, String key, List<String> arguments, boolean reloaded,
                            CompletableFuture<Object> raw, AtomicReference<CompletableFuture<?>> source,
                            CompletableFuture<RateLimitDecision> result) {
        if (result.isDone()) {
            return;
        }
        CompletableFuture<Object> attempt;
        try {
            attempt = executor.evalSha(sha, key, arguments);
        } catch (RuntimeException exception) {
            raw.completeExceptionally(exception);
            return;
        }
        if (attempt == null) {
            raw.completeExceptionally(new IllegalStateException("rate limit script executor returned no future"));
            return;
        }
        source.set(attempt);
        attempt.whenComplete((value, error) -> {
            if (error == null) {
                raw.complete(value);
                return;
            }
            if (result.isDone()) {
                return;
            }
            Throwable cause = unwrap(error);
            if (reloaded || !isNoScript(cause)) {
                raw.completeExceptionally(error);
                return;
            }
            CompletableFuture<String> load;
            try {
                load = executor.loadScript(script.body());
            } catch (RuntimeException exception) {
                raw.completeExceptionally(exception);
                return;
            }
            if (load == null) {
                raw.completeExceptionally(new IllegalStateException("rate limit script executor returned no future"));
                return;
            }
            source.set(load);
            load.whenComplete((newSha, loadError) -> {
                if (loadError != null) {
                    raw.completeExceptionally(loadError);
                    return;
                }
                if (result.isDone()) {
                    return;
                }
                if (newSha == null || !DIGEST.matcher(newSha).matches()) {
                    raw.completeExceptionally(new RateLimitUnavailableException(
                            "Redis rate limit script load returned an invalid digest"));
                    return;
                }
                digest.set(newSha);
                runAttempt(newSha, key, arguments, true, raw, source, result);
            });
        });
    }

    private static RateLimitDecision parse(Object value, RateLimitPolicy policy) {
        if (!(value instanceof List<?> values) || values.size() != 4) {
            throw new RateLimitUnavailableException("invalid rate limit script result");
        }
        long allowed = integer(values.get(0));
        long remaining = integer(values.get(1));
        long retryAfterMillis = integer(values.get(2));
        long resetEpochSecond = integer(values.get(3));
        if (allowed != 0 && allowed != 1) {
            throw new RateLimitUnavailableException("invalid rate limit script result");
        }
        if (remaining < 0 || remaining > policy.capacity()
                || retryAfterMillis < 0 || resetEpochSecond < 1) {
            throw new RateLimitUnavailableException("invalid rate limit script result");
        }
        boolean isAllowed = allowed == 1;
        if ((isAllowed && retryAfterMillis != 0) || (!isAllowed && (retryAfterMillis < 1 || remaining != 0))) {
            throw new RateLimitUnavailableException("inconsistent rate limit script result");
        }
        return new RateLimitDecision(isAllowed, remaining, retryAfterMillis, resetEpochSecond);
    }

    private static long integer(Object value) {
        if (value instanceof Long number) {
            return number;
        }
        throw new RateLimitUnavailableException("invalid rate limit script result");
    }

    private static boolean isNoScript(Throwable error) {
        String message = error == null ? null : error.getMessage();
        return message != null && message.startsWith("NOSCRIPT");
    }

    private static Throwable unwrap(Throwable error) {
        Throwable cause = error;
        while ((cause instanceof CompletionException || cause instanceof ExecutionException)
                && cause.getCause() != null) {
            cause = cause.getCause();
        }
        return cause;
    }

    private static CompletableFuture<RateLimitDecision> failed(Throwable error) {
        return CompletableFuture.failedFuture(error);
    }

    public boolean isClosed() {
        return closed;
    }

    public int inFlight() {
        return inFlight.get();
    }

    @Override
    public void close() {
        closed = true;
        digest.set(null);
        for (CompletableFuture<?> future : pending) {
            future.cancel(true);
        }
    }
}
