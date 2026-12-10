package com.pppp.argusgate.core.invoker.dubbo;

import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import com.pppp.argusgate.core.config.DubboProperties;
import com.pppp.argusgate.core.error.GatewayErrorCode;
import com.pppp.argusgate.core.invoker.UpstreamCallException;
import com.pppp.argusgate.core.resilience.AttemptFailureKind;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Owns bounded blocking work and propagates deadline/cancellation to its queued FutureTask. */
public final class DubboCallExecutor implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(DubboCallExecutor.class);
    private final ThreadPoolExecutor workers;
    private final ScheduledThreadPoolExecutor deadlines;
    private final Set<CompletableFuture<?>> pending = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean closed = new AtomicBoolean();

    public DubboCallExecutor(DubboProperties properties) {
        properties.validate();
        workers = new ThreadPoolExecutor(properties.getCoreThreads(), properties.getMaxThreads(), 30,
                TimeUnit.SECONDS, properties.getQueueCapacity() == 0 ? new SynchronousQueue<>()
                : new ArrayBlockingQueue<>(properties.getQueueCapacity()), threads("argusgate-dubbo-"),
                new ThreadPoolExecutor.AbortPolicy());
        deadlines = new ScheduledThreadPoolExecutor(1, threads("argusgate-dubbo-deadline-"));
        deadlines.setRemoveOnCancelPolicy(true);
    }

    public <T> CompletableFuture<T> submit(Duration timeout, Callable<T> action) {
        return submit(timeout, action, () -> false, () -> false);
    }

    <T> CompletableFuture<T> submit(Duration timeout, Callable<T> action,
                                   java.util.function.BooleanSupplier dispatched) {
        return submit(timeout, action, dispatched, () -> false);
    }

    <T> CompletableFuture<T> submit(Duration timeout, Callable<T> action,
                                   java.util.function.BooleanSupplier dispatched,
                                   java.util.function.BooleanSupplier responded) {
        CompletableFuture<T> result = new CompletableFuture<>();
        if (closed.get()) { return CompletableFuture.failedFuture(unavailable()); }
        if (timeout.isZero() || timeout.isNegative()) { return CompletableFuture.failedFuture(timeout(false)); }
        pending.add(result);
        FutureTask<T> task = new FutureTask<>(action) {
            @Override protected void done() {
                if (isCancelled()) { result.cancel(true); return; }
                try { result.complete(get()); }
                catch (java.util.concurrent.ExecutionException failure) {
                    result.completeExceptionally(failure.getCause());
                } catch (InterruptedException failure) {
                    Thread.currentThread().interrupt();
                    result.cancel(true);
                }
            }
        };
        result.whenComplete((value, failure) -> {
            task.cancel(true);
            workers.remove(task);
            pending.remove(result);
        });
        try {
            var deadline = deadlines.schedule(() -> result.completeExceptionally(
                            timeout(dispatched.getAsBoolean(), responded.getAsBoolean())),
                    timeout.toNanos(), TimeUnit.NANOSECONDS);
            result.whenComplete((value, failure) -> deadline.cancel(false));
            if (closed.get()) { result.cancel(true); }
            else {
                workers.execute(task);
                if (result.isDone()) { workers.remove(task); }
            }
        } catch (RejectedExecutionException failure) {
            result.completeExceptionally(unavailable());
        }
        return result;
    }

    static UpstreamCallException unavailable() {
        return new UpstreamCallException(GatewayErrorCode.SERVICE_UNAVAILABLE, false, false, AttemptFailureKind.INTERNAL);
    }

    static UpstreamCallException timeout() { return timeout(true); }

    static UpstreamCallException timeout(boolean dispatched) { return timeout(dispatched, false); }

    static UpstreamCallException timeout(boolean dispatched, boolean responded) {
        if (responded) {
            return new UpstreamCallException(GatewayErrorCode.GATEWAY_TIMEOUT, false, false,
                    AttemptFailureKind.RESPONSE_TIMEOUT);
        }
        return new UpstreamCallException(GatewayErrorCode.GATEWAY_TIMEOUT, dispatched, dispatched,
                AttemptFailureKind.RESPONSE_TIMEOUT);
    }

    private static ThreadFactory threads(String prefix) {
        AtomicInteger sequence = new AtomicInteger();
        return action -> {
            Thread thread = new Thread(action, prefix + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }

    @Override public void close() {
        if (!closed.compareAndSet(false, true)) { return; }
        pending.forEach(future -> future.cancel(true));
        deadlines.shutdownNow();
        workers.shutdownNow();
        try {
            if (!workers.awaitTermination(2, TimeUnit.SECONDS)) { LOG.warn("Dubbo workers shutdown timed out"); }
        } catch (InterruptedException failure) { Thread.currentThread().interrupt(); }
    }
}
