package com.pppp.argusgate.core.llm.transport;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmTransportTest {
    @Test
    void preservesHeartbeatsAndCrLfAtEveryByteBoundary() {
        var decoder = new SseEventDecoder();
        String input = "\n: heartbeat\r\n\r\ndata: 中文\ndata: next\n\ndata:[DONE]\n\ndata: ignored\n\n";
        List<String> frames = new ArrayList<>();
        for (byte octet : input.getBytes(StandardCharsets.UTF_8)) {
            byte[] frame = decoder.next(ByteBuffer.wrap(new byte[]{octet}));
            if (frame != null) {
                frames.add(new String(frame, StandardCharsets.UTF_8));
                if (frames.size() == 2) {
                    assertThat(decoder.payload()).isEqualTo("中文\nnext");
                }
            }
        }
        assertThat(frames).containsExactly(": heartbeat\r\n\r\n", "data: 中文\ndata: next\n\n", "data:[DONE]\n\n");
        assertThat(decoder.done()).isTrue();
    }

    @Test
    void refusesOversizeEventsAndMalformedUtf8() {
        var decoder = new SseEventDecoder();
        assertThatThrownBy(() -> decoder.next(ByteBuffer.allocate(SseEventDecoder.MAX_EVENT_BYTES + 1)))
                .isInstanceOf(TransportFailure.class).hasMessage("PROTOCOL");
        assertThatThrownBy(() -> SseEventDecoder.data(new byte[]{(byte) 255})).hasMessage("PROTOCOL");
    }

    @Test
    void oneDemandDeliversOneEventAndCancelStopsReads() {
        AtomicInteger reads = new AtomicInteger();
        AtomicInteger cancels = new AtomicInteger();
        var stream = new ProviderEventStream(reads::incrementAndGet, cancels::incrementAndGet);
        var seen = new ArrayList<Integer>();
        stream.accept(List.of(new byte[]{1}, new byte[]{2}), false);
        stream.subscribe(new Flow.Subscriber<>() {
            public void onSubscribe(Flow.Subscription subscription) { }
            public void onNext(byte[] item) { seen.add((int) item[0]); }
            public void onError(Throwable failure) { throw new AssertionError(failure); }
            public void onComplete() { throw new AssertionError(); }
        });
        assertThat(seen).isEmpty();
        stream.request(1);
        assertThat(seen).containsExactly(1);
        stream.request(1);
        assertThat(reads).hasValue(0);
        stream.request(1);
        assertThat(reads).hasValue(1);
        stream.cancel();
        stream.accept(List.of(new byte[]{3}), true);
        stream.cancel();
        assertThat(cancels).hasValue(1);
        assertThat(seen).containsExactly(1, 2);
    }
}
