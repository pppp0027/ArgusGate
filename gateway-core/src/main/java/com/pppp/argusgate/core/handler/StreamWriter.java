package com.pppp.argusgate.core.handler;

import java.util.concurrent.Flow;
import java.util.concurrent.RejectedExecutionException;

import com.pppp.argusgate.core.request.GatewayResponse;
import com.pppp.argusgate.core.stream.CancellationSource;
import com.pppp.argusgate.core.stream.ResponseStream;
import com.pppp.argusgate.core.stream.StreamResult;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;

final class StreamWriter implements Flow.Subscriber<byte[]> {
    private final ChannelHandlerContext channel;
    private final ResponseStream stream;
    private Flow.Subscription subscription;
    private boolean requested;
    private boolean writing;
    private boolean ending;

    StreamWriter(ChannelHandlerContext channel, ResponseStream stream) {
        this.channel = channel;
        this.stream = stream;
    }

    void start(HttpVersion version, GatewayResponse response) {
        stream.completion().thenRun(channel::close);
        if (stream.isFinished()) {
            return;
        }
        DefaultHttpResponse headers = new DefaultHttpResponse(version, HttpResponseStatus.valueOf(response.status()));
        response.headers().forEach((name, values) -> headers.headers().set(name, values));
        headers.headers().remove(HttpHeaderNames.CONTENT_LENGTH);
        HttpUtil.setTransferEncodingChunked(headers, version.equals(HttpVersion.HTTP_1_1));
        HttpUtil.setKeepAlive(headers, false);
        channel.writeAndFlush(headers).addListener(write -> {
            if (!write.isSuccess()) {
                cancel();
            } else if (!stream.isFinished()) {
                stream.markCommitted();
                try {
                    stream.subscribe(this);
                } catch (RuntimeException failure) {
                    stream.finish(StreamResult.ABORTED);
                }
            }
        });
    }

    void cancel() {
        stream.finish(StreamResult.CANCELLED, CancellationSource.CLIENT_DISCONNECTED);
    }

    void requestIfWritable() {
        if (subscription != null && !stream.isFinished() && !requested && !writing && !ending
                && channel.channel().isActive() && channel.channel().isWritable()) {
            requested = true;
            try {
                subscription.request(1);
            } catch (RuntimeException failure) {
                stream.finish(StreamResult.ABORTED);
            }
        }
    }

    @Override
    public void onSubscribe(Flow.Subscription source) {
        enqueue(() -> {
            subscription = source;
            requestIfWritable();
        });
    }

    @Override
    public void onNext(byte[] event) {
        enqueue(() -> {
            requested = false;
            writing = true;
            channel.writeAndFlush(new DefaultHttpContent(Unpooled.wrappedBuffer(event))).addListener(write -> {
                writing = false;
                if (!write.isSuccess()) {
                    cancel();
                } else {
                    stream.markFirstWrite();
                    if (ending) {
                        end();
                    } else {
                        requestIfWritable();
                    }
                }
            });
        });
    }

    @Override
    public void onError(Throwable failure) {
        enqueue(() -> stream.finish(StreamResult.ABORTED));
    }

    @Override
    public void onComplete() {
        enqueue(() -> {
            ending = true;
            if (!writing) {
                end();
            }
        });
    }

    private void end() {
        if (!stream.isFinished()) {
            channel.writeAndFlush(LastHttpContent.EMPTY_LAST_CONTENT).addListener(write ->
                    stream.finish(write.isSuccess() ? StreamResult.COMPLETED : StreamResult.CANCELLED,
                            CancellationSource.CLIENT_DISCONNECTED));
        }
    }

    private void enqueue(Runnable task) {
        try {
            channel.executor().execute(() -> {
                if (!stream.isFinished() && channel.channel().isActive()) {
                    task.run();
                }
            });
        } catch (RejectedExecutionException stopped) {
            cancel();
        }
    }
}
