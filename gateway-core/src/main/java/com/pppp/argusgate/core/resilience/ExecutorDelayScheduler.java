package com.pppp.argusgate.core.resilience;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Bounded retry delay scheduler. The executor's delayed queue is unbounded by itself; the
 * semaphore bounds pending retries. Closing fails pending delays and prevents new scheduling.
 */
public final class ExecutorDelayScheduler implements DelayScheduler {

    public static final int DEFAULT_MAX_PENDING = 1024;
    private final ScheduledThreadPoolExecutor executor;
    private final Semaphore permits;
    private final Set<PendingDelay> pending = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final ThreadLocal<Boolean> completingDelay = new ThreadLocal<>();

    public ExecutorDelayScheduler() {
        this(1, DEFAULT_MAX_PENDING);
    }

    public ExecutorDelayScheduler(int threads, int maxPending) {
        this(createExecutor(threads, maxPending), maxPending);
    }

    /** Takes ownership of the supplied executor; used to control submission races in tests. */
    ExecutorDelayScheduler(ScheduledThreadPoolExecutor executor, int maxPending) {
        if (executor == null || maxPending < 1) {
            throw new IllegalArgumentException("scheduler executor and pending limit must be valid");
        }
        this.executor = executor;
        permits = new Semaphore(maxPending);
        executor.setRemoveOnCancelPolicy(true);
        executor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
    }

    private static ScheduledThreadPoolExecutor createExecutor(int threads, int maxPending) {
        if (threads < 1 || maxPending < 1) {
            throw new IllegalArgumentException("scheduler threads and pending limit must be positive");
        }
        return new ScheduledThreadPoolExecutor(threads, task -> {
            Thread thread = new Thread(task, "argusgate-retry-delay");
            thread.setDaemon(true);
            return thread;
        });
    }

    @Override
    public CompletableFuture<Void> schedule(Duration delay) {
        if (closed.get()) {
            return CompletableFuture.failedFuture(new RetrySchedulingException("retry scheduler is closed"));
        }
        if (!permits.tryAcquire()) {
            return CompletableFuture.failedFuture(new RetrySchedulingException("retry scheduler is saturated"));
        }
        PendingDelay delayTask = new PendingDelay();
        pending.add(delayTask);
        delayTask.future.whenComplete((ignored, failure) -> {
            if (delayTask.future.isCancelled()) {
                delayTask.cancel();
            }
        });
        // Closing may have drained the set before this registration became visible.
        if (closed.get()) {
            delayTask.fail(new RetrySchedulingException("retry scheduler is closed"));
            return delayTask.future;
        }
        try {
            ScheduledFuture<?> scheduled = executor.schedule(delayTask::complete, delayNanos(delay), TimeUnit.NANOSECONDS);
            delayTask.attach(scheduled);
            // A timer or close may have settled the delay before its handle was assigned.
            if (closed.get()) {
                delayTask.fail(new RetrySchedulingException("retry scheduler is closed"));
            }
        } catch (RejectedExecutionException exception) {
            delayTask.fail(new RetrySchedulingException("retry scheduler is closed"));
        }
        return delayTask.future;
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        // Stop submissions before draining; concurrent registrations either fail here or observe
        // closed in schedule, so none can remain stranded after the snapshot of pending work.
        executor.shutdownNow();
        for (PendingDelay delay : List.copyOf(pending)) {
            delay.fail(new RetrySchedulingException("retry scheduler is closed"));
        }
        // Completion callbacks run inline on the timer thread. Waiting for that same worker to
        // terminate would stall shutdown until the timeout expires.
        if (!Boolean.TRUE.equals(completingDelay.get())) {
            try {
                executor.awaitTermination(5, TimeUnit.SECONDS);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static long delayNanos(Duration delay) {
        if (delay == null || delay.isNegative()) {
            return 0;
        }
        try {
            return delay.toNanos();
        } catch (ArithmeticException exception) {
            return Long.MAX_VALUE;
        }
    }

    private final class PendingDelay {
        private final CompletableFuture<Void> future = new CompletableFuture<>();
        private final AtomicBoolean settled = new AtomicBoolean();
        private volatile ScheduledFuture<?> task;

        private void attach(ScheduledFuture<?> scheduled) {
            task = scheduled;
            if (settled.get()) {
                scheduled.cancel(false);
            }
        }

        private void complete() {
            completingDelay.set(true);
            try {
                if (closed.get()) {
                    fail(new RetrySchedulingException("retry scheduler is closed"));
                } else if (settled.compareAndSet(false, true)) {
                    cleanup(false);
                    future.complete(null);
                }
            } finally {
                completingDelay.remove();
            }
        }

        private void fail(Throwable failure) {
            if (settled.compareAndSet(false, true)) {
                cleanup(true);
                future.completeExceptionally(failure);
            }
        }

        private void cancel() {
            if (settled.compareAndSet(false, true)) {
                cleanup(true);
            }
        }

        private void cleanup(boolean cancelTask) {
            ScheduledFuture<?> scheduled = task;
            if (cancelTask && scheduled != null) {
                scheduled.cancel(false);
            }
            pending.remove(this);
            permits.release();
        }
    }
}
