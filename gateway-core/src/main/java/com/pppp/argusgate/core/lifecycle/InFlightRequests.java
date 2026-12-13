package com.pppp.argusgate.core.lifecycle;

import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * Logical-request admission shared by the request boundary and the business server shutdown.
 * Once shutdown begins no new request can enter the filter chain or create a client; the server
 * waits for registered requests in bounded time and cancels whatever remains.
 */
public final class InFlightRequests {

    private final Object monitor = new Object();
    private final Set<Registration> active = new HashSet<>();
    private boolean closed;

    /** Returns null when shutdown has started; callers must reject without touching dependencies. */
    public Registration tryEnter() {
        synchronized (monitor) {
            if (closed) {
                return null;
            }
            Registration registration = new Registration();
            active.add(registration);
            return registration;
        }
    }

    public int size() {
        synchronized (monitor) {
            return active.size();
        }
    }

    public void beginShutdown() {
        synchronized (monitor) {
            closed = true;
        }
    }

    /** Bounded wait used by the business server; an interrupt never extends the wait. */
    public boolean awaitZero(Duration timeout) {
        long remaining = timeout.toNanos();
        long deadline = System.nanoTime() + remaining;
        synchronized (monitor) {
            while (!active.isEmpty() && remaining > 0) {
                try {
                    monitor.wait(remaining / 1_000_000, (int) (remaining % 1_000_000));
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    return active.isEmpty();
                }
                remaining = deadline - System.nanoTime();
            }
            return active.isEmpty();
        }
    }

    /** Force-releases registrations that outlive the drain timeout. */
    public void cancelAll() {
        List<Registration> copy;
        synchronized (monitor) {
            copy = List.copyOf(active);
        }
        copy.forEach(Registration::cancel);
    }

    public final class Registration implements AutoCloseable {

        private boolean released;
        private boolean cancelRequested;
        private Runnable cancellation;

        public void attach(CompletableFuture<?> output) {
            onCancel(() -> output.cancel(true));
        }

        /** Replaces the cancellation target at stream handoff, replaying a concurrent shutdown. */
        public void onCancel(Runnable action) {
            boolean cancelNow;
            synchronized (monitor) {
                if (released) {
                    return;
                }
                cancellation = action;
                cancelNow = cancelRequested;
            }
            if (cancelNow) {
                action.run();
            }
        }

        public void cancel() {
            Runnable action;
            synchronized (monitor) {
                if (released) {
                    return;
                }
                cancelRequested = true;
                action = cancellation;
            }
            if (action != null) {
                action.run();
            }
        }

        @Override
        public void close() {
            synchronized (monitor) {
                if (released) {
                    return;
                }
                released = true;
                cancellation = null;
                active.remove(this);
                monitor.notifyAll();
            }
        }
    }
}
