package com.pppp.argusgate.core.ratelimit.redis;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RedisRateLimitRuntimeTest {

    @Test
    void startsExecutorAndLoadsScriptBeforeReportingRunning() {
        FakeExecutor executor = new FakeExecutor();
        RedisRateLimitRuntime runtime = runtime(executor);

        assertThat(runtime.isRunning()).isFalse();
        runtime.start();

        assertThat(runtime.isRunning()).isTrue();
        assertThat(executor.started).isTrue();
        assertThat(executor.loadScriptCalls).isEqualTo(1);
        assertThat(runtime.checker()).isNotNull();
        assertThat(runtime.getPhase()).isEqualTo(Integer.MAX_VALUE - 200);
        runtime.close();
    }

    @Test
    void closeStopsTheLimiterAndExecutorAndCannotRestart() {
        FakeExecutor executor = new FakeExecutor();
        RedisRateLimitRuntime runtime = runtime(executor);
        runtime.start();

        runtime.close();
        runtime.close();

        assertThat(runtime.isRunning()).isFalse();
        assertThat(executor.closed).isTrue();
        assertThatIllegalStateException().isThrownBy(runtime::start);
    }

    @Test
    void startupFailureClosesResourcesAndPropagatesWithoutLeakingAddresses() {
        FakeExecutor executor = new FakeExecutor();
        executor.startFailure = new IllegalStateException("test-only-private-address");
        RedisRateLimitRuntime runtime = runtime(executor);

        assertThatThrownBy(runtime::start).isInstanceOf(IllegalStateException.class)
                .hasMessage("Redis rate limit startup failed")
                .hasMessageNotContaining("test-only-private-address");
        assertThat(runtime.isRunning()).isFalse();
        assertThat(executor.closed).isTrue();
    }

    private static RedisRateLimitRuntime runtime(FakeExecutor executor) {
        RedisTokenBucketRateLimiter limiter = new RedisTokenBucketRateLimiter(executor,
                new TokenBucketScript(), Duration.ofSeconds(1), 10);
        return new RedisRateLimitRuntime(executor, limiter);
    }

    private static final class FakeExecutor implements RedisScriptExecutor {
        private boolean started;
        private boolean closed;
        private int loadScriptCalls;
        private RuntimeException startFailure;

        @Override
        public void start() {
            if (startFailure != null) {
                throw startFailure;
            }
            started = true;
        }

        @Override
        public CompletableFuture<String> loadScript(String script) {
            loadScriptCalls++;
            return CompletableFuture.completedFuture("a".repeat(40));
        }

        @Override
        public CompletableFuture<Object> evalSha(String digest, String key, List<String> arguments) {
            return CompletableFuture.completedFuture(List.of(1L, 9L, 0L, 1234L));
        }

        @Override
        public boolean isClosed() {
            return closed;
        }

        @Override
        public void close() {
            closed = true;
        }
    }
}
