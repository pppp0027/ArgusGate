package com.pppp.argusgate.core.server;

import java.net.URI;
import java.util.ArrayDeque;
import java.util.Deque;

import com.pppp.argusgate.core.config.GatewayConfigSnapshot;
import com.pppp.argusgate.core.error.GatewayErrorCode;
import com.pppp.argusgate.core.error.GatewayException;
import com.pppp.argusgate.core.handler.GatewayHttpHandler.RejectedRequest;
import com.pppp.argusgate.core.request.GatewayRequestProcessor;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.util.ReferenceCountUtil;

/** Per connection, before aggregation. HTTP/1 responses retire reservations in request order. */
final class RouteRequestSizeHandler extends ChannelDuplexHandler {
    private final int fallback;
    private final RequestBodyBudget budget;
    private final GatewayRequestProcessor processor;
    private final Deque<Long> reservations = new ArrayDeque<>();
    private GatewayConfigSnapshot snapshot;
    private HttpRequest request;
    private long remaining;
    private boolean discarding;

    RouteRequestSizeHandler(int fallback, RequestBodyBudget budget, GatewayRequestProcessor processor) {
        this.fallback = fallback;
        this.budget = budget;
        this.processor = processor;
    }

    GatewayConfigSnapshot snapshot() {
        return snapshot;
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object message) {
        if (discarding) {
            ReferenceCountUtil.release(message);
            return;
        }
        if (message instanceof HttpRequest start) {
            request = start;
            snapshot = processor.snapshot();
            remaining = limit(start);
            long declared = HttpUtil.getContentLength(start, -1);
            if (declared > remaining) {
                reject(ctx, message, GatewayErrorCode.PAYLOAD_TOO_LARGE);
                return;
            }
            long expected = HttpUtil.isTransferEncodingChunked(start) ? remaining : declared;
            long bytes = expected > fallback ? expected : 0;
            if (bytes > 0 && !budget.reserve(bytes)) {
                reject(ctx, message, GatewayErrorCode.SERVICE_UNAVAILABLE);
                return;
            }
            reservations.addLast(bytes);
        }
        if (message instanceof HttpContent content) {
            remaining -= content.content().readableBytes();
            if (remaining < 0) {
                reject(ctx, message, GatewayErrorCode.PAYLOAD_TOO_LARGE);
                return;
            }
        }
        ctx.fireChannelRead(message);
        if (message instanceof LastHttpContent) {
            request = null;
            snapshot = null;
        }
    }

    private int limit(HttpRequest start) {
        try {
            URI target = URI.create(start.uri());
            if (!target.isAbsolute() && target.getRawAuthority() == null && target.getRawFragment() == null) {
                var route = snapshot.routes().match(start.method().name(), target.getRawPath()).route();
                if (route.maxRequestSizeBytes() != null) {
                    return route.maxRequestSizeBytes();
                }
            }
        } catch (GatewayException | IllegalArgumentException ignored) {
            // Normal routing owns 400/404/405. Until then use the server limit.
        }
        return fallback;
    }

    private void reject(ChannelHandlerContext ctx, Object message, GatewayErrorCode code) {
        discarding = true;
        var event = new RejectedRequest(code, request.method().name(), request.uri(),
                GatewayRequestProcessor.traceId(request.headers().get("X-Trace-Id")));
        ReferenceCountUtil.release(message);
        ctx.fireUserEventTriggered(event);
    }

    @Override
    public void write(ChannelHandlerContext ctx, Object message, ChannelPromise promise) {
        if (message instanceof HttpResponse response && response.status().code() >= 200) {
            if (!HttpUtil.isKeepAlive(response)) {
                // A stream enables reads for disconnect detection but will never process pipelined requests.
                discarding = true;
                releaseAll();
            } else if (!reservations.isEmpty()) {
                releaseFirst();
            }
        }
        ctx.write(message, promise);
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) {
        releaseAll();
        ctx.fireChannelInactive();
    }

    private void releaseAll() {
        while (!reservations.isEmpty()) {
            releaseFirst();
        }
    }

    private void releaseFirst() {
        long bytes = reservations.removeFirst();
        if (bytes > 0) {
            budget.release(bytes);
        }
    }
}
