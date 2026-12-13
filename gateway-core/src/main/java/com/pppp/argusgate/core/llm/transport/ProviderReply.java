package com.pppp.argusgate.core.llm.transport;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;

/** A bounded response or a single-subscriber stream. No provider headers escape the transport. */
public final class ProviderReply {

    private final int status;
    private final byte[] body;
    private final Flow.Publisher<byte[]> events;
    private final Runnable cancel;
    private final CompletableFuture<TransportFailure.Kind> failure;

    ProviderReply(int status, byte[] body) {
        this(status, body, null, () -> {}, new CompletableFuture<>());
    }

    ProviderReply(int status, byte[] body, Flow.Publisher<byte[]> events, Runnable cancel,
                  CompletableFuture<TransportFailure.Kind> failure) {
        this.status = status;
        this.body = body;
        this.events = events;
        this.cancel = cancel;
        this.failure = failure;
    }

    public int status() {
        return status;
    }

    public byte[] body() {
        return body;
    }

    public Flow.Publisher<byte[]> events() {
        return events;
    }

    public void cancel() {
        cancel.run();
    }

    /** Exceptional stream termination only, independent of downstream subscription and demand. */
    public CompletableFuture<TransportFailure.Kind> failure() {
        return failure;
    }
}
