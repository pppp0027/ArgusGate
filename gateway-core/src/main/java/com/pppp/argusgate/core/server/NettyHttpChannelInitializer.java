package com.pppp.argusgate.core.server;

import com.pppp.argusgate.core.handler.GatewayHttpHandler;
import com.pppp.argusgate.core.invoker.HttpForwardingService;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.codec.TooLongFrameException;
import io.netty.handler.codec.http.HttpMessage;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.HttpUtil;

public final class NettyHttpChannelInitializer extends ChannelInitializer<SocketChannel> {

    private final int maxRequestSize;
    private final HttpForwardingService service;

    public NettyHttpChannelInitializer(int maxRequestSize, HttpForwardingService service) {
        this.maxRequestSize = maxRequestSize;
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
                // Report through the JSON error adapter, rather than Netty's default empty 413.
                ctx.fireExceptionCaught(new TooLongFrameException("request body exceeds configured limit"));
            }
        });
        channel.pipeline().addLast(new GatewayHttpHandler(service));
    }
}
