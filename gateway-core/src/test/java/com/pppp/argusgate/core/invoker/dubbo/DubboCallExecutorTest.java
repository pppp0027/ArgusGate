package com.pppp.argusgate.core.invoker.dubbo;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import com.pppp.argusgate.core.config.DubboProperties;
import com.pppp.argusgate.core.error.GatewayErrorCode;
import com.pppp.argusgate.core.invoker.UpstreamCallException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DubboCallExecutorTest {
    @Test void queueRejectionIsSafeAndCancelledQueuedWorkReleasesCapacity() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicBoolean queuedRan = new AtomicBoolean();
        try (var executor = executor(1)) {
            var active = executor.submit(Duration.ofSeconds(3), () -> { entered.countDown(); release.await(); return "active"; });
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            var queued = executor.submit(Duration.ofSeconds(3), () -> { queuedRan.set(true); return "queued"; });
            var rejected = executor.submit(Duration.ofSeconds(3), () -> "rejected");
            assertThatThrownBy(rejected::join).hasCauseInstanceOf(UpstreamCallException.class)
                    .satisfies(failure -> {
                        var safe = (UpstreamCallException) failure.getCause();
                        assertThat(safe.code()).isEqualTo(GatewayErrorCode.SERVICE_UNAVAILABLE);
                        assertThat(safe.downstreamFailure()).isFalse();
                    });
            queued.cancel(true);
            var replacement = executor.submit(Duration.ofSeconds(3), () -> Thread.currentThread().getName());
            release.countDown();
            assertThat(active.get(2, TimeUnit.SECONDS)).isEqualTo("active");
            assertThat(replacement.get(2, TimeUnit.SECONDS)).startsWith("argusgate-dubbo-");
            assertThat(queuedRan).isFalse();
        } finally { release.countDown(); }
    }

    @Test void timeoutIncludesQueueTimeAndDoesNotExecuteCancelledTask() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicBoolean queuedRan = new AtomicBoolean();
        try (var executor = executor(1)) {
            var active = executor.submit(Duration.ofSeconds(3), () -> { entered.countDown(); release.await(); return 1; });
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            var queued = executor.submit(Duration.ofMillis(40), () -> { queuedRan.set(true); return 2; });
            assertThatThrownBy(() -> queued.get(1, TimeUnit.SECONDS)).hasCauseInstanceOf(UpstreamCallException.class);
            var replacement = executor.submit(Duration.ofSeconds(3), () -> 3);
            release.countDown();
            assertThat(active.get(2, TimeUnit.SECONDS)).isEqualTo(1);
            assertThat(replacement.get(2, TimeUnit.SECONDS)).isEqualTo(3);
            assertThat(queuedRan).isFalse();
        } finally { release.countDown(); }
    }

    @Test void cancellingActiveWorkInterruptsItsFutureAndLateResultCannotWin() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), interrupted = new CountDownLatch(1);
        try (var executor = executor(0)) {
            var call = executor.submit(Duration.ofSeconds(3), () -> {
                entered.countDown();
                try { new CountDownLatch(1).await(); }
                catch (InterruptedException expected) { interrupted.countDown(); }
                return "late";
            });
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            call.cancel(true);
            assertThat(interrupted.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(call).isCancelled();
        }
    }

    @Test void timeoutAfterProviderResponseIsGatewayLocal() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicBoolean dispatched = new AtomicBoolean(), responded = new AtomicBoolean();
        try (var executor = executor(1)) {
            var call = executor.submit(Duration.ofMillis(50), () -> {
                dispatched.set(true);
                responded.set(true);
                entered.countDown();
                release.await(2, TimeUnit.SECONDS);
                return 1;
            }, dispatched::get, responded::get);
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> call.get(2, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(UpstreamCallException.class)
                    .satisfies(failure -> {
                        var safe = (UpstreamCallException) failure.getCause();
                        assertThat(safe.code()).isEqualTo(GatewayErrorCode.GATEWAY_TIMEOUT);
                        assertThat(safe.downstreamFailure()).isFalse();
                        assertThat(safe.retryable()).isFalse();
                    });
            release.countDown();
        } finally { release.countDown(); }
    }

    @Test void normalCompletionDoesNotLeaveTheWorkerInterruptedAndCloseRejectsNewWork() throws Exception {
        var executor = executor(1);
        assertThat(executor.submit(Duration.ofSeconds(2), () -> 1).get(2, TimeUnit.SECONDS)).isEqualTo(1);
        assertThat(executor.submit(Duration.ofSeconds(2), () -> Thread.currentThread().isInterrupted())
                .get(2, TimeUnit.SECONDS)).isFalse();
        executor.close(); executor.close();
        assertThatThrownBy(() -> executor.submit(Duration.ofSeconds(2), () -> 2).join())
                .hasCauseInstanceOf(UpstreamCallException.class);
    }

    static DubboCallExecutor executor(int queue) {
        DubboProperties properties = new DubboProperties();
        properties.setCoreThreads(1); properties.setMaxThreads(1); properties.setQueueCapacity(queue);
        return new DubboCallExecutor(properties);
    }
}
