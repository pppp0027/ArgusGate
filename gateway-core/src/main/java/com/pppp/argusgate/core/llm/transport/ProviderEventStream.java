package com.pppp.argusgate.core.llm.transport;

import java.util.ArrayDeque;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Flow;

/**
 * Bridges one bounded HTTP batch at a time to event demand. A single drainer serializes
 * callbacks (including reentrant request); upstream and downstream run outside the monitor.
 */
final class ProviderEventStream implements Flow.Publisher<byte[]>, Flow.Subscription {

    private final Runnable read;
    private final Runnable abort;
    private final ArrayDeque<byte[]> pending = new ArrayDeque<>();
    private Flow.Subscriber<? super byte[]> subscriber;
    private boolean subscribed;
    private boolean reading = true; // Transport owns first-event prefetch.
    private boolean draining;
    private boolean done;
    private boolean cancelled;
    private Throwable error;
    private long demand;

    ProviderEventStream(Runnable read, Runnable abort) {
        this.read = read;
        this.abort = abort;
    }

    @Override
    public void subscribe(Flow.Subscriber<? super byte[]> target) {
        Objects.requireNonNull(target);
        boolean duplicate;
        synchronized (this) {
            duplicate = subscribed;
            subscribed = true;
        }
        if (duplicate) {
            target.onSubscribe(new Flow.Subscription() {
                public void request(long n) {}
                public void cancel() {}
            });
            target.onError(new IllegalStateException("provider stream already subscribed"));
            return;
        }
        try {
            target.onSubscribe(this);
        } catch (RuntimeException invalidSubscriber) {
            cancel();
            return;
        }
        synchronized (this) {
            subscriber = target;
        }
        drain();
    }

    @Override
    public void request(long n) {
        if (n <= 0) {
            fail(new IllegalArgumentException("nonpositive stream demand"));
            abort.run();
            return;
        }
        synchronized (this) {
            demand = n > Long.MAX_VALUE - demand ? Long.MAX_VALUE : demand + n;
        }
        drain();
    }

    @Override
    public void cancel() {
        synchronized (this) {
            if (cancelled) {
                return;
            }
            cancelled = true;
            pending.clear();
        }
        abort.run();
    }

    void accept(List<byte[]> batch, boolean last) {
        synchronized (this) {
            if (cancelled || error != null || done) {
                return;
            }
            pending.addAll(batch);
            reading = false;
            done = last;
        }
        drain();
    }

    void fail(Throwable failure) {
        synchronized (this) {
            if (cancelled || error != null) {
                return;
            }
            error = failure;
            pending.clear();
        }
        drain();
    }

    private void drain() {
        synchronized (this) {
            if (draining || subscriber == null) {
                return;
            }
            draining = true;
        }
        while (true) {
            byte[] event = null;
            boolean terminal;
            synchronized (this) {
                if (cancelled) {
                    return;
                }
                terminal = error != null || (done && pending.isEmpty());
                if (terminal) {
                    cancelled = true;
                } else if (demand == 0 || reading) {
                    draining = false;
                    return;
                } else if (pending.isEmpty()) {
                    reading = true;
                } else {
                    event = pending.remove();
                    demand--;
                }
            }
            try {
                if (terminal) {
                    if (error == null) {
                        subscriber.onComplete();
                    } else {
                        subscriber.onError(error);
                    }
                    return;
                }
                if (event != null) {
                    subscriber.onNext(event);
                } else {
                    read.run();
                }
            } catch (RuntimeException invalidSubscriber) {
                cancel();
                return;
            }
        }
    }
}
