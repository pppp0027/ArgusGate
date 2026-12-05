package com.pppp.argusgate.core.handler;

import java.net.InetSocketAddress;
import java.net.URI;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;

import com.pppp.argusgate.core.error.GatewayErrorCode;
import com.pppp.argusgate.core.invoker.GatewayRequest;
import com.pppp.argusgate.core.invoker.GatewayResponse;
import com.pppp.argusgate.core.invoker.HttpForwardingService;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.TooLongFrameException;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;

public final class GatewayHttpHandler extends SimpleChannelInboundHandler<FullHttpRequest> {

    private static final int MAX_PIPELINED_REQUESTS = 8;
    private final HttpForwardingService service;
    private final Deque<Pending> pending = new ArrayDeque<>();
    private CompletableFuture<GatewayResponse> active;
    private boolean closing;

    public GatewayHttpHandler(HttpForwardingService service) {
        this.service = service;
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest request) {
        if (closing) {
            return;
        }
        String traceId = HttpForwardingService.traceId(request.headers().get("X-Trace-Id"));
        boolean head = request.method().name().equals("HEAD");
        if (!request.decoderResult().isSuccess()) {
            reject(ctx, GatewayErrorCode.BAD_REQUEST, traceId, head);
            return;
        }
        try {
            Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            request.headers().forEach(entry -> headers.computeIfAbsent(entry.getKey(), ignored -> new ArrayList<>())
                    .add(entry.getValue()));
            byte[] body = new byte[request.content().readableBytes()];
            request.content().getBytes(request.content().readerIndex(), body);
            String remote = ctx.channel().remoteAddress() instanceof InetSocketAddress address
                    ? address.getAddress().getHostAddress() : "unknown";
            GatewayRequest adapted = new GatewayRequest(request.method().name(), URI.create(request.uri()),
                    headers, body, remote, traceId);
            enqueue(ctx, new Pending(adapted, null, request.protocolVersion(), HttpUtil.isKeepAlive(request), head));
        } catch (IllegalArgumentException exception) {
            reject(ctx, GatewayErrorCode.BAD_REQUEST, traceId, head);
        }
        // SimpleChannelInboundHandler releases the original request, including all early-return paths.
    }

    private void reject(ChannelHandlerContext ctx, GatewayErrorCode code, String traceId, boolean head) {
        enqueue(ctx, new Pending(null, service.error(code, traceId), HttpVersion.HTTP_1_1, false, head));
    }

    private void enqueue(ChannelHandlerContext ctx, Pending request) {
        if (closing) {
            return;
        }
        if (pending.size() >= MAX_PIPELINED_REQUESTS) {
            ctx.close();
            return;
        }
        pending.addLast(request);
        closing = !request.keepAlive();
        ctx.channel().config().setAutoRead(false);
        drain(ctx);
    }

    private void drain(ChannelHandlerContext ctx) {
        if (active != null || !ctx.channel().isActive()) {
            return;
        }
        Pending next = pending.pollFirst();
        if (next == null) {
            if (!closing) {
                ctx.channel().config().setAutoRead(true);
            }
            return;
        }
        active = next.error() == null ? service.forward(next.request())
                : CompletableFuture.completedFuture(next.error());
        active.whenComplete((response, failure) -> {
            if (!ctx.channel().isActive()) {
                return;
            }
            try {
                ctx.executor().execute(() -> {
                    active = null;
                    if (!ctx.channel().isActive()) {
                        return;
                    }
                    GatewayResponse result = failure == null ? response
                            : service.error(GatewayErrorCode.INTERNAL_ERROR, traceIdOf(next));
                    write(ctx, next, result);
                });
            } catch (RejectedExecutionException ignored) {
                // The channel's EventLoop has already stopped; no ByteBuf has been allocated here.
            }
        });
    }

    private void write(ChannelHandlerContext ctx, Pending request, GatewayResponse response) {
        boolean bodyAllowed = !request.head() && response.status() != 204 && response.status() != 304;
        DefaultFullHttpResponse outbound = new DefaultFullHttpResponse(request.version(),
                HttpResponseStatus.valueOf(response.status()),
                bodyAllowed ? Unpooled.wrappedBuffer(response.body()) : Unpooled.EMPTY_BUFFER);
        response.headers().forEach((name, values) -> values.forEach(value -> outbound.headers().add(name, value)));
        outbound.headers().remove(HttpHeaderNames.TRANSFER_ENCODING);
        if (response.status() == 204) {
            outbound.headers().remove(HttpHeaderNames.CONTENT_LENGTH);
        } else if (!request.head() && response.status() != 304) {
            HttpUtil.setContentLength(outbound, response.body().length);
        } else if (request.head() && !outbound.headers().contains(HttpHeaderNames.CONTENT_LENGTH)) {
            HttpUtil.setContentLength(outbound, response.body().length);
        }
        HttpUtil.setKeepAlive(outbound, request.keepAlive());
        var write = ctx.writeAndFlush(outbound);
        if (!request.keepAlive()) {
            write.addListener(ChannelFutureListener.CLOSE);
        } else {
            write.addListener(future -> {
                if (!future.isSuccess()) {
                    ctx.close();
                } else {
                    drain(ctx);
                }
            });
        }
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        GatewayErrorCode code = cause instanceof TooLongFrameException
                ? GatewayErrorCode.PAYLOAD_TOO_LARGE : GatewayErrorCode.BAD_REQUEST;
        reject(ctx, code, HttpForwardingService.traceId(null), false);
    }

    private String traceIdOf(Pending pending) {
        return pending.request() == null ? HttpForwardingService.traceId(null) : pending.request().traceId();
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        closing = true;
        pending.clear();
        if (active != null) {
            active.cancel(true);
            active = null;
        }
        super.channelInactive(ctx);
    }

    private record Pending(GatewayRequest request, GatewayResponse error, HttpVersion version,
                           boolean keepAlive, boolean head) {
    }
}
