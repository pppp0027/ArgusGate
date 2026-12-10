package com.pppp.argusgate.core.lifecycle;

import com.pppp.argusgate.core.server.NettyHttpServer;
import org.springframework.context.SmartLifecycle;

/** Releases Netty transport after all higher-phase protocol and dependency lifecycles have stopped. */
public final class GatewayShutdownLifecycle implements SmartLifecycle {
    private final java.util.function.Supplier<NettyHttpServer> server;
    private volatile boolean running;
    public GatewayShutdownLifecycle(java.util.function.Supplier<NettyHttpServer> server) { this.server = server; }
    @Override public void start() { running = true; }
    @Override public void stop() {
        NettyHttpServer transport = server.get();
        transport.stop();
        transport.releaseTransport();
        running = false;
    }
    @Override public boolean isRunning() { return running; }
    @Override public int getPhase() { return Integer.MIN_VALUE; }
}
