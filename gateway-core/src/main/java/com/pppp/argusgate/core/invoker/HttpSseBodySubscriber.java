package com.pppp.argusgate.core.invoker;

import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.pppp.argusgate.core.stream.ResponseStream;
import com.pppp.argusgate.core.stream.StreamResult;

/** Prefetch one JDK delivery, then pull only when the transport has acknowledged the previous write. */
final class HttpSseBodySubscriber implements HttpResponse.BodySubscriber<byte[]> {
    private static final int MAX_BATCH_BYTES = 64 * 1024;

    private final Duration idleTimeout;
    private final ResponseStream stream = new ResponseStream(this::subscribe, this::cancel, ignored -> {});
    // The JDK serializes body callbacks. Publish the next slot before waking the writer so that
    // a terminal signal arriving immediately after data can never overtake those bytes.
    private volatile CompletableFuture<byte[]> next = new CompletableFuture<>();
    private final CompletableFuture<byte[]> body = next;
    private byte[] first;
    private volatile Flow.Subscription upstream;
    private volatile boolean cancelled;

    HttpSseBodySubscriber(Duration idleTimeout) {
        this.idleTimeout = idleTimeout;
    }

    ResponseStream stream(byte[] initial) {
        first = initial;
        return stream;
    }

    @Override
    public CompletionStage<byte[]> getBody() {
        return body;
    }

    @Override
    public void onSubscribe(Flow.Subscription subscription) {
        upstream = subscription;
        if (cancelled) {
            subscription.cancel();
        } else {
            subscription.request(1);
        }
    }

    @Override
    public void onNext(List<ByteBuffer> buffers) {
        long size = buffers.stream().mapToLong(ByteBuffer::remaining).sum();
        if (size > MAX_BATCH_BYTES) {
            onError(new IOException("SSE delivery exceeds 64 KiB"));
            upstream.cancel();
            return;
        }
        if (size == 0) {
            upstream.request(1);
            return;
        }
        byte[] bytes = new byte[(int) size];
        ByteBuffer target = ByteBuffer.wrap(bytes);
        buffers.forEach(target::put);
        var current = next;
        next = new CompletableFuture<>();
        current.complete(bytes);
    }

    @Override
    public void onError(Throwable failure) {
        next.completeExceptionally(failure);
    }

    @Override
    public void onComplete() {
        next.complete(null);
    }

    void cancel() {
        cancelled = true;
        var subscription = upstream;
        if (subscription != null) {
            subscription.cancel();
        }
        next.cancel(false);
    }

    private void subscribe(Flow.Subscriber<? super byte[]> writer) {
        writer.onSubscribe(new Flow.Subscription() {
            @Override
            public void request(long count) {
                if (cancelled) {
                    return;
                }
                if (first != null) {
                    byte[] bytes = first;
                    first = null;
                    writer.onNext(bytes);
                    return;
                }
                var pending = next;
                pending.orTimeout(idleTimeout.toMillis(), TimeUnit.MILLISECONDS).whenComplete((bytes, error) -> {
                    if (error instanceof TimeoutException) {
                        stream.finish(StreamResult.IDLE_TIMEOUT);
                    } else if (error != null) {
                        writer.onError(error);
                    } else if (bytes == null) {
                        writer.onComplete();
                    } else {
                        writer.onNext(bytes);
                    }
                });
                if (!pending.isDone()) {
                    upstream.request(1);
                }
            }

            @Override
            public void cancel() {
                stream.finish(StreamResult.CANCELLED);
            }
        });
    }
}
