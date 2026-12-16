package com.pppp.argusgate.core.stream;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.function.Consumer;

/**
 * One response, one body subscriber and one terminal decision. The producer owns prefetch and
 * deadlines; only the transport can report successful completion, after its final write succeeds.
 */
public final class ResponseStream {

    private final Flow.Publisher<byte[]> publisher;
    private final Runnable cancelUpstream;
    private final Consumer<StreamResult> onTerminal;
    private final CompletableFuture<StreamResult> completion = new CompletableFuture<>();
    private boolean subscribed;
    private volatile boolean committed;
    private volatile long firstWriteNanos;
    private volatile boolean finished;
    private volatile CancellationSource cancellationSource = CancellationSource.UNSPECIFIED;

    public ResponseStream(Flow.Publisher<byte[]> publisher, Runnable cancelUpstream,
                          Consumer<StreamResult> onTerminal) {
        this.publisher = Objects.requireNonNull(publisher);
        this.cancelUpstream = Objects.requireNonNull(cancelUpstream);
        this.onTerminal = Objects.requireNonNull(onTerminal);
    }

    public void subscribe(Flow.Subscriber<? super byte[]> subscriber) {
        Objects.requireNonNull(subscriber);
        synchronized (this) {
            if (subscribed || finished) {
                throw new IllegalStateException("response stream is no longer available");
            }
            subscribed = true;
        }
        publisher.subscribe(subscriber);
    }

    public CompletionStage<StreamResult> completion() {
        return completion.minimalCompletionStage();
    }

    public boolean isFinished() {
        return finished;
    }

    public boolean committed() {
        return committed;
    }

    /** Called only by the transport after the response header write succeeds. */
    public synchronized void markCommitted() {
        if (!finished) {
            committed = true;
        }
    }

    /** Monotonic timestamp of the first successful event write, or zero if none succeeded. */
    public long firstWriteNanos() {
        return firstWriteNanos;
    }

    public synchronized void markFirstWrite() {
        if (!finished && firstWriteNanos == 0) {
            firstWriteNanos = System.nanoTime();
        }
    }

    public CancellationSource cancellationSource() {
        return cancellationSource;
    }

    /** Deadlines and shutdown can win even before the body is subscribed. Never call out under lock. */
    public void finish(StreamResult result) {
        finish(result, CancellationSource.UNSPECIFIED);
    }

    /**
     * Terminal decision with the cancellation cause. Only the first terminal decision and its
     * cause are accepted; later completions, deadlines, disconnects or shutdown calls are ignored.
     */
    public void finish(StreamResult result, CancellationSource source) {
        Objects.requireNonNull(result);
        synchronized (this) {
            if (finished) {
                return;
            }
            finished = true;
            if (result == StreamResult.CANCELLED) {
                cancellationSource = source == null ? CancellationSource.UNSPECIFIED : source;
            }
        }
        if (result != StreamResult.COMPLETED) {
            try {
                cancelUpstream.run();
            } catch (RuntimeException ignored) {
                // A faulty cancellation hook must not skip settlement.
            }
        }
        try {
            onTerminal.accept(result);
        } catch (RuntimeException ignored) {
            // Accounting failures must not change the result or strand transport/observers.
        } finally {
            completion.complete(result);
        }
    }
}
