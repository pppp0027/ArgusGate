package com.pppp.argusgate.core.stream;

import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ResponseStreamTest {

    @Test
    void firstTerminalDecisionFreezesResultAndCancellationSource() {
        AtomicInteger cancellations = new AtomicInteger();
        AtomicInteger terminals = new AtomicInteger();
        ResponseStream stream = stream(cancellations, terminals);

        stream.finish(StreamResult.CANCELLED, CancellationSource.SHUTDOWN);
        stream.finish(StreamResult.CANCELLED, CancellationSource.CLIENT_DISCONNECTED);
        stream.finish(StreamResult.COMPLETED);

        assertThat(stream.completion().toCompletableFuture().join()).isEqualTo(StreamResult.CANCELLED);
        assertThat(stream.cancellationSource()).isEqualTo(CancellationSource.SHUTDOWN);
        assertThat(cancellations).hasValue(1);
        assertThat(terminals).hasValue(1);
    }

    @Test
    void completedStreamIgnoresLaterClientDisconnect() {
        AtomicInteger cancellations = new AtomicInteger();
        ResponseStream stream = stream(cancellations, new AtomicInteger());

        stream.finish(StreamResult.COMPLETED);
        stream.finish(StreamResult.CANCELLED, CancellationSource.CLIENT_DISCONNECTED);

        assertThat(stream.completion().toCompletableFuture().join()).isEqualTo(StreamResult.COMPLETED);
        assertThat(stream.cancellationSource()).isEqualTo(CancellationSource.UNSPECIFIED);
        assertThat(cancellations).hasValue(0);
    }

    private static ResponseStream stream(AtomicInteger cancellations, AtomicInteger terminals) {
        return new ResponseStream(subscriber -> subscriber.onSubscribe(new Flow.Subscription() {
            @Override public void request(long count) { }
            @Override public void cancel() { }
        }), cancellations::incrementAndGet, result -> terminals.incrementAndGet());
    }
}
