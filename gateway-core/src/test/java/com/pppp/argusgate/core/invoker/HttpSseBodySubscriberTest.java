package com.pppp.argusgate.core.invoker;

import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import com.pppp.argusgate.core.stream.StreamResult;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class HttpSseBodySubscriberTest {
    @Test
    void slowWriterPausesReadsAndIdleDeadlineOnlyRunsDuringDemand() throws Exception {
        var reads = new AtomicLong();
        var body = new HttpSseBodySubscriber(Duration.ofMillis(100));
        body.onSubscribe(new Flow.Subscription() {
            public void request(long count) { reads.addAndGet(count); }
            public void cancel() { reads.set(-1); }
        });
        assertThat(reads).hasValue(1);
        body.onNext(List.of(ByteBuffer.wrap(new byte[]{1}), ByteBuffer.wrap(new byte[]{2})));
        var stream = body.stream(body.getBody().toCompletableFuture().join());
        class SlowWriter implements Flow.Subscriber<byte[]> {
            Flow.Subscription demand;
            byte[] received;
            public void onSubscribe(Flow.Subscription subscription) { demand = subscription; }
            public void onNext(byte[] bytes) { received = bytes; }
            public void onComplete() { throw new AssertionError(); }
            public void onError(Throwable failure) { throw new AssertionError(failure); }
        }
        var writer = new SlowWriter();
        stream.subscribe(writer);
        writer.demand.request(1);
        assertThat(writer.received).containsExactly(1, 2);
        assertThat(reads).hasValue(1);
        assertThat(stream.isFinished()).isFalse();
        writer.demand.request(1);
        assertThat(reads).hasValue(2);
        assertThat(stream.completion().toCompletableFuture().get(2, TimeUnit.SECONDS))
                .isEqualTo(StreamResult.IDLE_TIMEOUT);
        assertThat(reads).hasValue(-1);
    }
}
