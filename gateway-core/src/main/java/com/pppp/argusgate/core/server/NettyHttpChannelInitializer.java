package com.pppp.argusgate.core.server;

import com.pppp.argusgate.core.config.GatewayProperties;
import com.pppp.argusgate.core.request.ClientIpResolver;
import com.pppp.argusgate.core.handler.GatewayHttpHandler;
import com.pppp.argusgate.core.request.GatewayRequestProcessor;
import com.pppp.argusgate.core.error.GatewayErrorCode;
import com.pppp.argusgate.core.handler.GatewayHttpHandler.RejectedRequest;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.codec.http.HttpMessage;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.HttpUtil;

public final class NettyHttpChannelInitializer extends ChannelInitializer<SocketChannel> {

    private final int maxRequestSize;
    private final ClientIpResolver addresses;
    private final GatewayRequestProcessor service;

    public NettyHttpChannelInitializer(GatewayProperties.Server server, GatewayRequestProcessor service) {
        this.maxRequestSize = Math.toIntExact(server.getMaxRequestSize().toBytes());
        this.addresses = new ClientIpResolver(server.getTrustedProxies());
        this.service = service;
    }

    @Override
    protected void initChannel(SocketChannel channel) {
        channel.pipeline().addLast(new HttpServerCodec());
        channel.pipeline().addLast(new HttpObjectAggregator(maxRequestSize) {
            @Override
            protected Object newContinueResponse(HttpMessage start, int maxContentLength, ChannelPipeline pipeline) {
                if (HttpUtil.getContentLength(start, -1) > maxContentLength) {
                    return null;
                }
                return super.newContinueResponse(start, maxContentLength, pipeline);
            }

            @Override
            protected void handleOversizedMessage(ChannelHandlerContext ctx, HttpMessage oversized) {
                // Retain only safe request metadata so rejected requests share JSON errors and access logging.
                HttpRequest request = oversized instanceof HttpRequest value ? value : null;
                ctx.fireUserEventTriggered(new RejectedRequest(GatewayErrorCode.PAYLOAD_TOO_LARGE,
                        request == null ? "-" : request.method().name(), request == null ? null : request.uri(),
                        GatewayRequestProcessor.traceId(oversized.headers().get("X-Trace-Id"))));
            }
        });
        channel.pipeline().addLast(new GatewayHttpHandler(service, addresses));
    }
}
