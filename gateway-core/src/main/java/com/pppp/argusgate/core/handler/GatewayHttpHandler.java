package com.pppp.argusgate.core.handler;

import java.net.InetSocketAddress;
import java.net.URI;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Supplier;

import com.pppp.argusgate.core.config.GatewayConfigSnapshot;
import com.pppp.argusgate.core.error.GatewayErrorCode;
import com.pppp.argusgate.core.error.GatewayErrors;
import com.pppp.argusgate.core.request.ClientIpResolver;
import com.pppp.argusgate.core.request.GatewayRequest;
import com.pppp.argusgate.core.request.GatewayResponse;
import com.pppp.argusgate.core.request.GatewayRequestProcessor;
import com.pppp.argusgate.core.stream.CancellationSource;
import com.pppp.argusgate.core.stream.StreamResult;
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
    private final GatewayRequestProcessor service;
    private final ClientIpResolver addresses;
    private final Supplier<GatewayConfigSnapshot> snapshot;
    private final Deque<Pending> pending = new ArrayDeque<>();
    private CompletableFuture<GatewayResponse> active;
    private StreamWriter writer;
    private boolean closing;

    public GatewayHttpHandler(GatewayRequestProcessor service) {
        this(service, new ClientIpResolver(List.of()), service::snapshot);
    }

    public GatewayHttpHandler(GatewayRequestProcessor service, ClientIpResolver addresses,
                              Supplier<GatewayConfigSnapshot> snapshot) {
        this.snapshot = snapshot;
        this.addresses = addresses;
        this.service = service;
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest request) {
        if (closing) {
            return;
        }
        String traceId = GatewayRequestProcessor.traceId(request.headers().get("X-Trace-Id"));
        boolean head = request.method().name().equals("HEAD");
        if (!request.decoderResult().isSuccess()) {
            reject(ctx, new RejectedRequest(GatewayErrorCode.BAD_REQUEST,
                    request.method().name(), request.uri(), traceId));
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
            // The HTTP/1 decoder maps each header octet to the corresponding Latin-1 character.
            URI target = URI.create(request.uri());
            if (!"/v1/chat/completions".equals(target.getRawPath())) {
                remote = addresses.resolve(remote, headers);
            }
            GatewayRequest adapted = new GatewayRequest(request.method().name(), target,
                    headers, body, remote, traceId, java.nio.charset.StandardCharsets.ISO_8859_1);
            enqueue(ctx, new Pending(adapted, null, request.protocolVersion(), HttpUtil.isKeepAlive(request), head, snapshot.get()));
        } catch (IllegalArgumentException exception) {
            reject(ctx, new RejectedRequest(GatewayErrorCode.BAD_REQUEST,
                    request.method().name(), request.uri(), traceId));
        }
        // SimpleChannelInboundHandler releases the original request, including all early-return paths.
    }

    private void reject(ChannelHandlerContext ctx, RejectedRequest rejected) {
        enqueue(ctx, new Pending(null, rejected, HttpVersion.HTTP_1_1, false, "HEAD".equals(rejected.method()), snapshot.get()));
    }

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object event) throws Exception {
        if (event instanceof RejectedRequest rejected) {
            reject(ctx, rejected);
        } else {
            ctx.fireUserEventTriggered(event);
        }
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
        active = next.rejection() == null ? service.process(next.request(), next.snapshot())
                : service.reject(next.rejection().code(), next.rejection().method(),
                        next.rejection().target(), next.rejection().traceId(), next.snapshot());
        if (next.request() != null && "/v1/chat/completions".equals(next.request().path())) {
            ctx.channel().config().setAutoRead(true);
        }
        active.whenComplete((response, failure) -> {
            boolean cancelled = failure != null
                    && GatewayErrors.unwrap(failure) instanceof CancellationException;
            if (!ctx.channel().isActive()) {
                cancelStream(response, CancellationSource.CLIENT_DISCONNECTED);
                return;
            }
            try {
                ctx.executor().execute(() -> {
                    active = null;
                    if (cancelled) {
                        closing = true;
                        pending.clear();
                        cancelStream(response, CancellationSource.UNSPECIFIED);
                        ctx.close();
                        return;
                    }
                    if (!ctx.channel().isActive()) {
                        cancelStream(response, CancellationSource.CLIENT_DISCONNECTED);
                        return;
                    }
                    GatewayResponse result = failure == null ? response
                            : service.error(GatewayErrorCode.INTERNAL_ERROR, traceIdOf(next));
                    write(ctx, next, result);
                });
            } catch (RejectedExecutionException ignored) {
                cancelStream(response, CancellationSource.SHUTDOWN);
            }
        });
    }

    private static void cancelStream(GatewayResponse response, CancellationSource source) {
        if (response != null && response.stream() != null) {
            response.stream().finish(StreamResult.CANCELLED, source);
        }
    }

    @Override
    public void channelWritabilityChanged(ChannelHandlerContext ctx) throws Exception {
        if (writer != null) {
            writer.requestIfWritable();
        }
        super.channelWritabilityChanged(ctx);
    }

    private void write(ChannelHandlerContext ctx, Pending request, GatewayResponse response) {
        if (response.stream() != null) {
            closing = true;
            pending.clear();
            ctx.channel().config().setAutoRead(true);
            writer = new StreamWriter(ctx, response.stream());
            writer.start(request.version(), response);
            return;
        }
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
        if (writer != null) {
            writer.cancel();
            return;
        }
        GatewayErrorCode code = cause instanceof TooLongFrameException
                ? GatewayErrorCode.PAYLOAD_TOO_LARGE : GatewayErrorCode.BAD_REQUEST;
        reject(ctx, new RejectedRequest(code, "-", null, GatewayRequestProcessor.traceId(null)));
    }

    private String traceIdOf(Pending pending) {
        return pending.request() == null ? pending.rejection().traceId() : pending.request().traceId();
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        closing = true;
        pending.clear();
        if (writer != null) {
            writer.cancel();
        }
        if (active != null) {
            service.cancel(active, CancellationSource.CLIENT_DISCONNECTED);
            active = null;
        }
        super.channelInactive(ctx);
    }

    public record RejectedRequest(GatewayErrorCode code, String method, String target, String traceId) { }

    private record Pending(GatewayRequest request, RejectedRequest rejection, HttpVersion version,
                           boolean keepAlive, boolean head, GatewayConfigSnapshot snapshot) {
    }
}
