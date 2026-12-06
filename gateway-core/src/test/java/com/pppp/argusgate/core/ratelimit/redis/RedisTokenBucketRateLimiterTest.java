package com.pppp.argusgate.core.ratelimit.redis;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.pppp.argusgate.core.ratelimit.RateLimitBucketKey;
import com.pppp.argusgate.core.ratelimit.RateLimitDecision;
import com.pppp.argusgate.core.ratelimit.RateLimitUnavailableException;
import com.pppp.argusgate.model.route.RateLimitDimension;
import com.pppp.argusgate.model.route.RateLimitPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Timeout(10)
class RedisTokenBucketRateLimiterTest {

    private static final RateLimitPolicy POLICY = new RateLimitPolicy(10, 1, Duration.ofSeconds(1),
            RateLimitDimension.OWNER);
    private static final String DIGEST = "a".repeat(40);
    private static final String RELOADED_DIGEST = "b".repeat(40);

    @Test
    void activateLoadsTheVersionedScriptAndChecksUseTheHashedKeyAndPolicyArguments() throws Exception {
        FakeExecutor executor = new FakeExecutor();
        RedisTokenBucketRateLimiter limiter = limiter(executor, Duration.ofSeconds(1), 10);
        limiter.activate();

        assertThat(executor.scripts).singleElement().satisfies(script -> {
            assertThat(script).contains("token bucket, version 1", "redis.call('TIME')", "HMGET", "PEXPIRE");
        });

        executor.enqueueEval(CompletableFuture.completedFuture(List.of(1L, 9L, 0L, 1234L)));
        RateLimitDecision decision = limiter.check("demo", POLICY, "owner-a").get(1, TimeUnit.SECONDS);

        assertThat(decision).isEqualTo(new RateLimitDecision(true, 9, 0, 1234));
        assertThat(executor.evals).singleElement().satisfies(eval -> {
            assertThat(eval.digest()).isEqualTo(DIGEST);
            assertThat(eval.key()).isEqualTo(RateLimitBucketKey.from("demo", RateLimitDimension.OWNER,
                    "owner-a"));
            assertThat(eval.arguments()).containsExactly("10", "1", "1000");
        });
        assertThat(limiter.inFlight()).isZero();
    }

    @Test
    void differentRouteAndDimensionValuesUseDifferentKeys() throws Exception {
        FakeExecutor executor = new FakeExecutor();
        RedisTokenBucketRateLimiter limiter = limiter(executor, Duration.ofSeconds(1), 10);
        limiter.activate();
        executor.enqueueEval(CompletableFuture.completedFuture(List.of(1L, 9L, 0L, 1234L)));
        executor.enqueueEval(CompletableFuture.completedFuture(List.of(1L, 8L, 0L, 1234L)));

        limiter.check("demo", POLICY, "owner-a").get(1, TimeUnit.SECONDS);
        limiter.check("demo", POLICY, "owner-b").get(1, TimeUnit.SECONDS);

        assertThat(executor.evals).hasSize(2);
        assertThat(executor.evals.get(0).key()).isNotEqualTo(executor.evals.get(1).key());
    }

    @Test
    void noscriptReloadsOnceAndRetriesThroughTheNewDigest() throws Exception {
        FakeExecutor executor = new FakeExecutor();
        RedisTokenBucketRateLimiter limiter = limiter(executor, Duration.ofSeconds(1), 10);
        limiter.activate();
        executor.enqueueEval(CompletableFuture.failedFuture(
                new IllegalStateException("NOSCRIPT No matching script. Use EVAL.")));
        executor.enqueueLoad(CompletableFuture.completedFuture(RELOADED_DIGEST));
        executor.enqueueEval(CompletableFuture.completedFuture(List.of(1L, 9L, 0L, 1234L)));

        assertThat(limiter.check("demo", POLICY, "owner-a").get(1, TimeUnit.SECONDS).allowed()).isTrue();

        assertThat(executor.scripts).hasSize(2);
        assertThat(executor.evals).hasSize(2);
        assertThat(executor.evals.get(0).digest()).isEqualTo(DIGEST);
        assertThat(executor.evals.get(1).digest()).isEqualTo(RELOADED_DIGEST);
        assertThat(executor.evals.get(1).key()).isEqualTo(executor.evals.get(0).key());
        assertThat(executor.evals.get(1).arguments()).isEqualTo(executor.evals.get(0).arguments());
    }

    @Test
    void secondNoscriptInTheSameCheckFailsWithoutAnotherReload() {
        FakeExecutor executor = new FakeExecutor();
        RedisTokenBucketRateLimiter limiter = limiter(executor, Duration.ofSeconds(1), 10);
        limiter.activate();
        executor.enqueueEval(CompletableFuture.failedFuture(new IllegalStateException("NOSCRIPT first")));
        executor.enqueueLoad(CompletableFuture.completedFuture(RELOADED_DIGEST));
        executor.enqueueEval(CompletableFuture.failedFuture(new IllegalStateException("NOSCRIPT second")));

        assertUnavailable(limiter.check("demo", POLICY, "owner-a"));

        assertThat(executor.scripts).hasSize(2);
        assertThat(executor.evals).hasSize(2);
    }

    @Test
    void invalidScriptResultsAreConvertedToUnavailableWithoutLeakingValues() {
        List<Object> invalidResults = new ArrayList<>();
        invalidResults.add("not-a-list");
        invalidResults.add(List.of(1L, 9L, 0L));
        invalidResults.add(List.of("1", 9L, 0L, 1234L));
        invalidResults.add(List.of(2L, 9L, 0L, 1234L));
        invalidResults.add(List.of(1L, 11L, 0L, 1234L));
        invalidResults.add(List.of(1L, 9L, 5L, 1234L));
        invalidResults.add(List.of(0L, 1L, 5L, 1234L));
        invalidResults.add(List.of(0L, 0L, 0L, 1234L));
        invalidResults.add(List.of(1L, 9L, 0L, 0L));
        invalidResults.add(List.of(-1L, 9L, 0L, 1234L));

        for (Object invalid : invalidResults) {
            FakeExecutor executor = new FakeExecutor();
            RedisTokenBucketRateLimiter limiter = limiter(executor, Duration.ofSeconds(1), 10);
            limiter.activate();
            executor.enqueueEval(CompletableFuture.completedFuture(invalid));
            assertUnavailable(limiter.check("demo", POLICY, "owner-a"));
        }
    }

    @Test
    void maxInFlightRejectsImmediatelyAndReleasesExactlyOnceOnSuccess() throws Exception {
        FakeExecutor executor = new FakeExecutor();
        RedisTokenBucketRateLimiter limiter = limiter(executor, Duration.ofSeconds(1), 1);
        limiter.activate();

        CompletableFuture<RateLimitDecision> first = limiter.check("demo", POLICY, "owner-a");
        assertThat(first).isNotDone();
        assertThat(limiter.inFlight()).isEqualTo(1);
        assertUnavailable(limiter.check("demo", POLICY, "owner-a"));
        assertThat(limiter.inFlight()).isEqualTo(1);

        executor.issuedEvals.get(0).complete(List.of(1L, 9L, 0L, 1234L));
        assertThat(first.get(1, TimeUnit.SECONDS).allowed()).isTrue();
        assertThat(limiter.inFlight()).isZero();

        CompletableFuture<RateLimitDecision> third = limiter.check("demo", POLICY, "owner-a");
        executor.issuedEvals.get(1).complete(List.of(0L, 0L, 500L, 1234L));
        assertThat(third.get(1, TimeUnit.SECONDS).allowed()).isFalse();
        assertThat(limiter.inFlight()).isZero();
    }

    @Test
    void commandTimeoutCompletesTheCheckAndReleasesThePermitOnce() throws Exception {
        FakeExecutor executor = new FakeExecutor();
        RedisTokenBucketRateLimiter limiter = limiter(executor, Duration.ofMillis(40), 10);
        limiter.activate();

        CompletableFuture<RateLimitDecision> result = limiter.check("demo", POLICY, "owner-a");
        assertThatThrownBy(() -> result.get(1, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .hasCauseInstanceOf(TimeoutException.class);
        assertThat(limiter.inFlight()).isZero();

        executor.issuedEvals.get(0).complete(List.of(1L, 9L, 0L, 1234L));
        assertThat(limiter.inFlight()).isZero();
    }

    @Test
    void cancellationReleasesThePermitOnceAndCancelsTheUnderlyingCommand() {
        FakeExecutor executor = new FakeExecutor();
        RedisTokenBucketRateLimiter limiter = limiter(executor, Duration.ofSeconds(1), 10);
        limiter.activate();

        CompletableFuture<RateLimitDecision> result = limiter.check("demo", POLICY, "owner-a");
        assertThat(result.cancel(true)).isTrue();

        assertThat(result).isCancelled();
        assertThat(limiter.inFlight()).isZero();
        assertThat(executor.issuedEvals.get(0)).isCancelled();
        assertThatThrownBy(result::join).isInstanceOf(CancellationException.class);
    }

    @Test
    void synchronousExecutorFailureReleasesThePermitAndMapsToUnavailable() {
        FakeExecutor executor = new FakeExecutor();
        executor.throwOnEval = true;
        RedisTokenBucketRateLimiter limiter = limiter(executor, Duration.ofSeconds(1), 10);
        limiter.activate();

        assertUnavailable(limiter.check("demo", POLICY, "owner-a"));
        assertThat(limiter.inFlight()).isZero();
    }

    @Test
    void checkBeforeActivationFailsWithoutTouchingTheExecutor() {
        FakeExecutor executor = new FakeExecutor();
        RedisTokenBucketRateLimiter limiter = limiter(executor, Duration.ofSeconds(1), 10);

        assertUnavailable(limiter.check("demo", POLICY, "owner-a"));
        assertThat(executor.evals).isEmpty();
        assertThat(limiter.inFlight()).isZero();
    }

    @Test
    void activationRejectsInvalidOrMissingDigests() {
        FakeExecutor executor = new FakeExecutor();
        executor.enqueueLoad(CompletableFuture.completedFuture("short"));
        RedisTokenBucketRateLimiter limiter = limiter(executor, Duration.ofSeconds(1), 10);
        assertThatThrownBy(limiter::activate).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("invalid digest");

        FakeExecutor missing = new FakeExecutor();
        missing.enqueueLoad(CompletableFuture.completedFuture(null));
        assertThatThrownBy(() -> limiter(missing, Duration.ofSeconds(1), 10).activate())
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void closeCancelsPendingChecksAndRejectsLaterChecksWithoutNewCommands() {
        FakeExecutor executor = new FakeExecutor();
        RedisTokenBucketRateLimiter limiter = limiter(executor, Duration.ofSeconds(1), 10);
        limiter.activate();
        CompletableFuture<RateLimitDecision> pending = limiter.check("demo", POLICY, "owner-a");
        int commandsBeforeClose = executor.evals.size();

        limiter.close();

        assertThat(limiter.isClosed()).isTrue();
        assertThat(pending).isCancelled();
        assertThat(limiter.inFlight()).isZero();
        assertThat(executor.issuedEvals.get(0)).isCancelled();
        assertUnavailable(limiter.check("demo", POLICY, "owner-a"));
        assertThat(executor.evals).hasSize(commandsBeforeClose);
    }

    private static RedisTokenBucketRateLimiter limiter(FakeExecutor executor, Duration timeout, int max) {
        return new RedisTokenBucketRateLimiter(executor, new TokenBucketScript(), timeout, max);
    }

    private static void assertUnavailable(CompletableFuture<RateLimitDecision> result) {
        assertThatThrownBy(result::join)
                .isInstanceOf(CompletionException.class)
                .hasCauseInstanceOf(RateLimitUnavailableException.class)
                .hasMessageNotContaining("test-only");
    }

    private record EvalCall(String digest, String key, List<String> arguments) {
    }

    private static final class FakeExecutor implements RedisScriptExecutor {
        private final Deque<CompletableFuture<String>> loads = new ArrayDeque<>();
        private final Deque<CompletableFuture<Object>> evalsQueue = new ArrayDeque<>();
        private final List<String> scripts = new ArrayList<>();
        private final List<EvalCall> evals = new ArrayList<>();
        private final List<CompletableFuture<Object>> issuedEvals = new ArrayList<>();
        private boolean throwOnEval;
        private boolean closed;

        @Override
        public void start() {
        }

        @Override
        public CompletableFuture<String> loadScript(String script) {
            scripts.add(script);
            CompletableFuture<String> next = loads.poll();
            return next == null ? CompletableFuture.completedFuture(DIGEST) : next;
        }

        @Override
        public CompletableFuture<Object> evalSha(String digest, String key, List<String> arguments) {
            if (throwOnEval) {
                throw new IllegalStateException("test-only executor failure");
            }
            evals.add(new EvalCall(digest, key, List.copyOf(arguments)));
            CompletableFuture<Object> next = evalsQueue.poll();
            if (next == null) {
                next = new CompletableFuture<>();
            }
            issuedEvals.add(next);
            return next;
        }

        @Override
        public boolean isClosed() {
            return closed;
        }

        @Override
        public void close() {
            closed = true;
        }

        void enqueueEval(CompletableFuture<Object> result) {
            evalsQueue.add(result);
        }

        void enqueueLoad(CompletableFuture<String> result) {
            loads.add(result);
        }
    }
}
