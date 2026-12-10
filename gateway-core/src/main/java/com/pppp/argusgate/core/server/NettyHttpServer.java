package com.pppp.argusgate.core.server;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import com.pppp.argusgate.core.config.GatewayProperties;
import com.pppp.argusgate.core.lifecycle.GatewayLifecycleState;
import com.pppp.argusgate.core.lifecycle.InFlightRequests;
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
    private final InFlightRequests inFlight;
    private final GatewayLifecycleState lifecycle;
    private final ChannelGroup connections = new DefaultChannelGroup(GlobalEventExecutor.INSTANCE);
    private volatile boolean running;
    private final boolean deferTransportRelease;
    private boolean drained;
    private Channel serverChannel;
    private EventLoopGroup acceptors;
    private EventLoopGroup workers;

    public NettyHttpServer(GatewayProperties properties, GatewayRequestProcessor service,
                           InFlightRequests inFlight, GatewayLifecycleState lifecycle) {
        this(properties, service, inFlight, lifecycle, false);
    }

    public NettyHttpServer(GatewayProperties properties, GatewayRequestProcessor service,
                           InFlightRequests inFlight, GatewayLifecycleState lifecycle, boolean deferTransportRelease) {
        this.deferTransportRelease = deferTransportRelease;
        this.properties = properties;
        this.service = service;
        this.inFlight = inFlight;
        this.lifecycle = lifecycle;
    }

    @Override
    public synchronized void start() {
        if (running) {
            return;
        }
        if (lifecycle.shuttingDown()) {
            throw new IllegalStateException("business server lifecycle is closed");
        }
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
            lifecycle.running();
            LOG.info("ArgusGate HTTP listener started on port {}", port());
        } catch (RuntimeException exception) {
            stop();
            releaseTransport();
            throw new IllegalStateException("Cannot bind argusgate.server.port=" + properties.getServer().getPort(), exception);
        }
    }

    /**
     * Shutdown order: non-ready lifecycle, reject new logical requests, stop accepting connections,
     * bounded in-flight drain, force-cancel leftovers, then release channels and event loops.
     */
    @Override
    public synchronized void stop() {
        if (drained) { return; }
        drained = true;
        lifecycle.stopping();
        running = false;
        inFlight.beginShutdown();
        Channel listener = serverChannel;
        serverChannel = null;
        if (listener != null) {
            listener.close().awaitUninterruptibly(2, TimeUnit.SECONDS);
        }
        Duration drainTimeout = properties.getLifecycle().getShutdownTimeout();
        if (!inFlight.awaitZero(drainTimeout)) {
            inFlight.cancelAll();
            inFlight.awaitZero(Duration.ofSeconds(1));
        }
        if (!deferTransportRelease) { releaseTransport(); }
    }

    /** Final phase, after protocol clients and discovery have stopped. Safe to repeat. */
    public synchronized void releaseTransport() {
        connections.close().awaitUninterruptibly(5, TimeUnit.SECONDS);
        shutdown(acceptors);
        shutdown(workers);
        acceptors = null;
        workers = null;
        lifecycle.stopped();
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
