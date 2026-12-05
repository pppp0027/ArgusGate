package com.pppp.argusgate.core.server;

import java.net.InetSocketAddress;
import java.util.concurrent.TimeUnit;

import com.pppp.argusgate.core.config.GatewayProperties;
import com.pppp.argusgate.core.request.GatewayRequestProcessor;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.group.ChannelGroup;
import io.netty.channel.group.DefaultChannelGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.util.concurrent.GlobalEventExecutor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

public final class NettyHttpServer implements SmartLifecycle {

    private static final Logger LOG = LoggerFactory.getLogger(NettyHttpServer.class);
    private final GatewayProperties properties;
    private final GatewayRequestProcessor service;
    private final ChannelGroup connections = new DefaultChannelGroup(GlobalEventExecutor.INSTANCE);
    private volatile boolean running;
    private Channel serverChannel;
    private EventLoopGroup acceptors;
    private EventLoopGroup workers;

    public NettyHttpServer(GatewayProperties properties, GatewayRequestProcessor service) {
        this.properties = properties;
        this.service = service;
    }

    @Override
    public synchronized void start() {
        if (running) {
            return;
        }
        properties.validatedRoutes();
        acceptors = new NioEventLoopGroup(1);
        workers = new NioEventLoopGroup(Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors())));
        try {
            serverChannel = new ServerBootstrap().group(acceptors, workers).channel(NioServerSocketChannel.class)
                    .childOption(ChannelOption.TCP_NODELAY, true)
                    .childOption(ChannelOption.SO_KEEPALIVE, true)
                    .childHandler(new NettyHttpChannelInitializer(
                            (int) properties.getServer().getMaxRequestSize().toBytes(), service))
                    .handler(new ChannelInboundHandlerAdapter() {
                        @Override
                        public void channelRead(ChannelHandlerContext ctx, Object message) {
                            if (message instanceof Channel child) {
                                connections.add(child);
                            }
                            ctx.fireChannelRead(message);
                        }
                    })
                    .bind(properties.getServer().getPort()).syncUninterruptibly().channel();
            running = true;
            LOG.info("ArgusGate HTTP listener started on port {}", port());
        } catch (RuntimeException exception) {
            stop();
            throw new IllegalStateException("Cannot bind argusgate.server.port=" + properties.getServer().getPort(), exception);
        }
    }

    @Override
    public synchronized void stop() {
        running = false;
        if (serverChannel != null) {
            serverChannel.close().awaitUninterruptibly(5, TimeUnit.SECONDS);
            serverChannel = null;
        }
        connections.close().awaitUninterruptibly(5, TimeUnit.SECONDS);
        shutdown(acceptors);
        shutdown(workers);
        acceptors = null;
        workers = null;
    }

    private void shutdown(EventLoopGroup group) {
        if (group == null) {
            return;
        }
        group.shutdownGracefully(0, 5, TimeUnit.SECONDS).awaitUninterruptibly(6, TimeUnit.SECONDS);
    }

    public int port() {
        Channel channel = serverChannel;
        return channel == null ? -1 : ((InetSocketAddress) channel.localAddress()).getPort();
    }

    @Override
    public boolean isRunning() { return running; }

    @Override
    public int getPhase() { return Integer.MAX_VALUE; }
}
