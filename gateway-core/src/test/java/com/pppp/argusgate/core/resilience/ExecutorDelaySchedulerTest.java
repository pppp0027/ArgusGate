package com.pppp.argusgate.core.resilience;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Delayed;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Timeout(10)
class ExecutorDelaySchedulerTest {

    @Test
    void boundsPendingDelaysAndReleasesCapacityOnCompletionAndCancellationExactlyOnce() {
        ManualExecutor executor = new ManualExecutor();
        try (ExecutorDelayScheduler scheduler = new ExecutorDelayScheduler(executor, 1)) {
            CompletableFuture<Void> first = scheduler.schedule(Duration.ofSeconds(1));
            assertFailure(scheduler.schedule(Duration.ZERO), "saturated");
            executor.tasks.get(0).run();
            assertThat(first).isCompletedWithValue(null);
            CompletableFuture<Void> cancelled = scheduler.schedule(Duration.ofSeconds(1));
            assertThat(cancelled.cancel(false)).isTrue();
            assertThat(executor.tasks.get(1).isCancelled()).isTrue();
            executor.commands.get(1).run();
            CompletableFuture<Void> replacement = scheduler.schedule(Duration.ofSeconds(1));
            assertThat(replacement).isNotDone();
            assertFailure(scheduler.schedule(Duration.ZERO), "saturated");
        }
    }

    @Test
    void closeCancelsAllPendingTasksAndLateTimerCallbacksCannotCompleteDelaysOrRetries() {
        ManualExecutor executor = new ManualExecutor();
        ExecutorDelayScheduler scheduler = new ExecutorDelayScheduler(executor, 2);
        CompletableFuture<Void> first = scheduler.schedule(Duration.ofSeconds(1));
        CompletableFuture<Void> second = scheduler.schedule(Duration.ofSeconds(1));
        List<String> retries = new ArrayList<>();
        first.thenRun(() -> retries.add("first"));
        second.thenRun(() -> retries.add("second"));
        scheduler.close();
        scheduler.close();
        assertFailure(first, "closed");
        assertFailure(second, "closed");
        assertThat(executor.tasks).allSatisfy(task -> assertThat(task.isCancelled()).isTrue());
        executor.commands.forEach(Runnable::run);
        assertThat(retries).isEmpty();
        assertFailure(scheduler.schedule(Duration.ZERO), "closed");
        assertThat(executor.tasks).hasSize(2);
    }

    @Test
    void closeBetweenTaskSubmissionAndHandleAssignmentCancelsTheLateHandle() {
        ManualExecutor executor = new ManualExecutor();
        ExecutorDelayScheduler scheduler = new ExecutorDelayScheduler(executor, 1);
        executor.beforeReturn = scheduler::close;
        CompletableFuture<Void> scheduled = scheduler.schedule(Duration.ofSeconds(1));
        assertFailure(scheduled, "closed");
        assertThat(executor.tasks.get(0).isCancelled()).isTrue();
        executor.commands.get(0).run();
        assertFailure(scheduled, "closed");
    }

    @Test
    void closeCompletesARegisteredDelayWhileSubmissionIsBlockedOnAnotherThread() throws Exception {
        ManualExecutor executor = new ManualExecutor();
        CountDownLatch submitted = new CountDownLatch(1);
        CountDownLatch returnHandle = new CountDownLatch(1);
        executor.beforeReturn = () -> {
            submitted.countDown();
            try {
                if (!returnHandle.await(5, TimeUnit.SECONDS)) {
                    throw new AssertionError("task handle was not released");
                }
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new AssertionError(exception);
            }
        };
        ExecutorDelayScheduler scheduler = new ExecutorDelayScheduler(executor, 1);
        ExecutorService caller = Executors.newSingleThreadExecutor();
        try {
            Future<CompletableFuture<Void>> submission = caller.submit(() -> scheduler.schedule(Duration.ofSeconds(1)));
            assertThat(submitted.await(5, TimeUnit.SECONDS)).isTrue();
            scheduler.close();
            assertFailure(scheduler.schedule(Duration.ZERO), "closed");
            returnHandle.countDown();
            assertFailure(submission.get(5, TimeUnit.SECONDS), "closed");
            assertThat(executor.tasks.get(0).isCancelled()).isTrue();
        } finally {
            returnHandle.countDown();
            scheduler.close();
            caller.shutdownNow();
            assertThat(caller.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void completionBeforeTaskHandleAssignmentStillReleasesCapacityOnce() {
        ManualExecutor executor = new ManualExecutor();
        executor.beforeReturn = () -> executor.tasks.get(executor.tasks.size() - 1).run();
        try (ExecutorDelayScheduler scheduler = new ExecutorDelayScheduler(executor, 1)) {
            assertThat(scheduler.schedule(Duration.ZERO)).isCompletedWithValue(null);
            executor.beforeReturn = () -> { };
            CompletableFuture<Void> next = scheduler.schedule(Duration.ofSeconds(1));
            assertThat(next).isNotDone();
            assertFailure(scheduler.schedule(Duration.ZERO), "saturated");
        }
    }

    @Test
    void rejectedSubmissionReleasesCapacityAndDoesNotLeakPendingWork() {
        ManualExecutor executor = new ManualExecutor();
        executor.rejectNext = true;
        try (ExecutorDelayScheduler scheduler = new ExecutorDelayScheduler(executor, 1)) {
            assertFailure(scheduler.schedule(Duration.ofSeconds(1)), "closed");
            CompletableFuture<Void> next = scheduler.schedule(Duration.ofSeconds(1));
            executor.tasks.get(0).run();
            assertThat(next).isCompletedWithValue(null);
        }
    }

    @Test
    void cancellationRemovesRealDelayedQueueEntriesBeforeAllowingMoreWork() {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1);
        try (ExecutorDelayScheduler scheduler = new ExecutorDelayScheduler(executor, 1)) {
            for (int i = 0; i < 20; i++) {
                CompletableFuture<Void> future = scheduler.schedule(Duration.ofDays(1));
                assertThat(executor.getQueue()).hasSize(1);
                future.cancel(false);
                assertThat(executor.getQueue()).isEmpty();
            }
        }
        assertThat(executor.isTerminated()).isTrue();
    }

    @Test
    void retainsNanosecondPrecisionAndSaturatesUnrepresentableDelayWithoutLeakingCapacity() {
        ManualExecutor executor = new ManualExecutor();
        try (ExecutorDelayScheduler scheduler = new ExecutorDelayScheduler(executor, 1)) {
            CompletableFuture<Void> tiny = scheduler.schedule(Duration.ofNanos(123));
            assertThat(executor.delayNanos).isEqualTo(123);
            tiny.cancel(false);
            CompletableFuture<Void> enormous = scheduler.schedule(Duration.ofSeconds(Long.MAX_VALUE));
            assertThat(executor.delayNanos).isEqualTo(Long.MAX_VALUE);
            enormous.cancel(false);
            CompletableFuture<Void> next = scheduler.schedule(Duration.ZERO);
            executor.tasks.get(2).run();
            assertThat(next).isCompletedWithValue(null);
        }
    }

    @Test
    void closingFromACompletionCallbackDoesNotWaitForItsOwnExecutorThread() throws Exception {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        executor.execute(() -> {
            entered.countDown();
            try {
                if (!release.await(5, TimeUnit.SECONDS)) {
                    throw new AssertionError("worker was not released");
                }
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
        });
        ExecutorDelayScheduler scheduler = new ExecutorDelayScheduler(executor, 1);
        try {
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            CompletableFuture<Void> closed = scheduler.schedule(Duration.ZERO).thenRun(scheduler::close);
            release.countDown();
            closed.get(1, TimeUnit.SECONDS);
            assertThat(executor.isShutdown()).isTrue();
            assertFailure(scheduler.schedule(Duration.ZERO), "closed");
        } finally {
            release.countDown();
            scheduler.close();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    private static void assertFailure(CompletableFuture<Void> future, String message) {
        assertThatThrownBy(future::join).isInstanceOf(CompletionException.class)
                .hasCauseInstanceOf(RetrySchedulingException.class).hasMessageContaining(message);
    }

    private static final class ManualExecutor extends ScheduledThreadPoolExecutor {
        private final List<ManualTask> tasks = new ArrayList<>();
        private final List<Runnable> commands = new ArrayList<>();
        private Runnable beforeReturn = () -> { };
        private boolean rejectNext;
        private long delayNanos;

        private ManualExecutor() {
            super(1);
        }

        @Override
        public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
            if (isShutdown() || rejectNext) {
                rejectNext = false;
                throw new RejectedExecutionException("test submission rejected");
            }
            delayNanos = unit.toNanos(delay);
            ManualTask task = new ManualTask(command);
            tasks.add(task);
            commands.add(command);
            beforeReturn.run();
            return task;
        }
    }

    private static final class ManualTask extends FutureTask<Void> implements ScheduledFuture<Void> {
        private ManualTask(Runnable command) {
            super(command, null);
        }

        @Override
        public long getDelay(TimeUnit unit) {
            return 0;
        }

        @Override
        public int compareTo(Delayed other) {
            return 0;
        }
    }
}
