package com.pppp.argusgate.core.handler;

import java.net.URI;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pppp.argusgate.core.config.GatewayConfigStore;
import com.pppp.argusgate.core.error.GatewayErrors;
import com.pppp.argusgate.core.lifecycle.InFlightRequests;
import com.pppp.argusgate.core.observability.GatewayMetrics;
import com.pppp.argusgate.core.request.GatewayRequestProcessor;
import com.pppp.argusgate.core.request.GatewayResponse;
import com.pppp.argusgate.core.stream.CancellationSource;
import com.pppp.argusgate.core.stream.ResponseStream;
import com.pppp.argusgate.core.stream.StreamResult;
import com.pppp.argusgate.model.config.GatewayConfigCandidate;
import com.pppp.argusgate.model.route.AuthPolicy;
import com.pppp.argusgate.model.route.Route;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.util.ReferenceCountUtil;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class LlmStreamWriterTest {
    private final AtomicInteger demand = new AtomicInteger();
    private final AtomicInteger cancellations = new AtomicInteger();
    private final AtomicInteger terminals = new AtomicInteger();
    private final AtomicInteger calls = new AtomicInteger();
    private final InFlightRequests inFlight = new InFlightRequests();
    private final AtomicReference<Flow.Subscriber<? super byte[]>> subscriber = new AtomicReference<>();
    private final ResponseStream stream = new ResponseStream(target -> {
        subscriber.set(target);
        target.onSubscribe(new Flow.Subscription() {
            public void request(long count) {
                assertThat(count).isOne();
                demand.incrementAndGet();
            }
            public void cancel() { cancellations.incrementAndGet(); }
        });
    }, cancellations::incrementAndGet, result -> terminals.incrementAndGet());

    private GatewayHttpHandler handler() {
        var route = new Route("test", "/", Set.of("POST"), URI.create("http://localhost"), 0, AuthPolicy.NONE);
        var store = new GatewayConfigStore(new GatewayConfigCandidate(List.of(route), List.of()), Clock.systemUTC());
        var processor = new GatewayRequestProcessor(store, List.of(), context -> {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture(GatewayResponse.streaming(Map.of(), stream));
        }, new GatewayErrors(new ObjectMapper()), inFlight, GatewayMetrics.NOOP);
        return new GatewayHttpHandler(processor);
    }

    private DefaultFullHttpRequest request() {
        return new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/",
                Unpooled.buffer().writeByte(1));
    }

    @Test
    void writabilityPausesDemandAndShutdownDropsLateEventsAndPipelinedRequests() {
        var channel = new EmbeddedChannel(handler());
        var outbound = channel.unsafe().outboundBuffer();
        outbound.setUserDefinedWritability(1, false);
        var first = request();
        var next = request();
        channel.writeInbound(first, next);
        channel.runPendingTasks();
        assertThat(first.refCnt()).isZero();
        assertThat(next.refCnt()).isZero();
        assertThat(channel.<HttpResponse>readOutbound().status().code()).isEqualTo(200);
        assertThat(demand).hasValue(0);
        outbound.setUserDefinedWritability(1, true);
        channel.runPendingTasks();
        assertThat(demand).hasValue(1);
        outbound.setUserDefinedWritability(1, false);
        subscriber.get().onNext(new byte[]{1});
        channel.runPendingTasks();
        assertThat(demand).hasValue(1);
        HttpContent content = channel.readOutbound();
        assertThat(content.content().readByte()).isEqualTo((byte) 1);
        assertThat(content.release()).isTrue();
        outbound.setUserDefinedWritability(1, true);
        channel.runPendingTasks();
        assertThat(demand).hasValue(2);
        inFlight.beginShutdown();
        inFlight.cancelAll();
        subscriber.get().onNext(new byte[]{2});
        subscriber.get().onComplete();
        stream.finish(StreamResult.MAX_DURATION);
        channel.runPendingTasks();
        assertThat(stream.completion().toCompletableFuture().join()).isEqualTo(StreamResult.CANCELLED);
        assertThat(stream.cancellationSource()).isEqualTo(CancellationSource.SHUTDOWN);
        assertThat(inFlight.size()).isZero();
        assertThat(calls).hasValue(1);
        assertThat(cancellations).hasValue(1);
        assertThat(terminals).hasValue(1);
        assertThat(channel.isActive()).isFalse();
        assertThat(channel.finishAndReleaseAll()).isFalse();
    }

    @Test
    void onlyFinalWriteAcknowledgementCompletesTheRequest() {
        var pending = new AtomicReference<ChannelPromise>();
        var channel = new EmbeddedChannel(new ChannelOutboundHandlerAdapter() {
            @Override public void write(ChannelHandlerContext context, Object message, ChannelPromise promise) {
                if (message instanceof LastHttpContent) {
                    ReferenceCountUtil.release(message);
                    pending.set(promise);
                } else {
                    context.write(message, promise);
                }
            }
        }, handler());
        channel.writeInbound(request());
        channel.runPendingTasks();
        subscriber.get().onNext(new byte[]{1});
        subscriber.get().onComplete();
        channel.runPendingTasks();
        assertThat(inFlight.size()).isOne();
        assertThat(stream.isFinished()).isFalse();
        pending.get().setFailure(new IllegalStateException());
        channel.runPendingTasks();
        assertThat(inFlight.size()).isZero();
        assertThat(cancellations).hasValue(1);
        assertThat(terminals).hasValue(1);
        assertThat(stream.completion().toCompletableFuture().join()).isEqualTo(StreamResult.CANCELLED);
        assertThat(stream.cancellationSource()).isEqualTo(CancellationSource.CLIENT_DISCONNECTED);
        channel.finishAndReleaseAll();
    }
}
