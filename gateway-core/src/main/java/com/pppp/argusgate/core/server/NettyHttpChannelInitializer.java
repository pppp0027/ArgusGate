package com.pppp.argusgate.core.server;

import com.pppp.argusgate.core.config.GatewayProperties;
import com.pppp.argusgate.core.request.ClientIpResolver;
import com.pppp.argusgate.core.handler.GatewayHttpHandler;
import com.pppp.argusgate.core.request.GatewayRequestProcessor;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;

public final class NettyHttpChannelInitializer extends ChannelInitializer<SocketChannel> {

    private final int maxRequestSize;
    private final ClientIpResolver addresses;
    private final RequestBodyBudget budget;
    private final GatewayRequestProcessor service;

    public NettyHttpChannelInitializer(GatewayProperties.Server server, GatewayRequestProcessor service) {
        this.maxRequestSize = Math.toIntExact(server.getMaxRequestSize().toBytes());
        this.addresses = new ClientIpResolver(server.getTrustedProxies());
        this.service = service;
        this.budget = new RequestBodyBudget(server.getLargeRequestBudget().toBytes());
    }

    @Override
    protected void initChannel(SocketChannel channel) {
        channel.pipeline().addLast(new HttpServerCodec());
        var limits = new RouteRequestSizeHandler(maxRequestSize, budget, service);
        channel.pipeline().addLast(limits);
        channel.pipeline().addLast(new HttpObjectAggregator(Integer.MAX_VALUE));
        channel.pipeline().addLast(new GatewayHttpHandler(service, addresses, limits::snapshot));
    }
}
