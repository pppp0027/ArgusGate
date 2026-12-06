package com.pppp.argusgate.core.config.nacos;

import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import com.pppp.argusgate.core.config.GatewayConfigStore;
import com.pppp.argusgate.core.registry.ServiceSubscriptionCoordinator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

public final class NacosGatewayRuntime implements SmartLifecycle, AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(NacosGatewayRuntime.class);
    private final NacosConfigSource source;
    private final GatewayConfigStore store;
    private final ServiceSubscriptionCoordinator subscriptions;
    private final ScheduledThreadPoolExecutor monitor;
    private volatile boolean running;
    private boolean closed;
    private volatile boolean monitorFailureLogged;
    private Runnable publicationRegistration = () -> { };

    public NacosGatewayRuntime(NacosConfigSource source, GatewayConfigStore store,
                              ServiceSubscriptionCoordinator subscriptions) {
        this.source = source;
        this.store = store;
        this.subscriptions = subscriptions;
        monitor = new ScheduledThreadPoolExecutor(1, task -> {
            Thread thread = new Thread(task, "argusgate-nacos-status");
            thread.setDaemon(true);
            return thread;
        });
        monitor.setRemoveOnCancelPolicy(true);
    }

    @Override
    public synchronized void start() {
        if (running) { return; }
        if (closed) { throw new IllegalStateException("Nacos runtime has been closed"); }
        try {
            publicationRegistration = store.onPublish(
                    snapshot -> subscriptions.reconcile(snapshot.version(), snapshot.referencedServices()));
            source.activate();
            monitor.scheduleWithFixedDelay(this::checkConnectionsOnce, 0, 1, TimeUnit.SECONDS);
            running = true;
        } catch (RuntimeException exception) {
            close();
            throw exception;
        }
    }

    void checkConnectionsOnce() {
        boolean failed = false;
        try {
            source.checkConnection();
        } catch (RuntimeException exception) {
            failed = true;
        }
        try {
            subscriptions.checkConnection();
        } catch (RuntimeException exception) {
            failed = true;
        }
        if (!failed) {
            monitorFailureLogged = false;
        } else if (!monitorFailureLogged) {
            monitorFailureLogged = true;
            LOG.warn("nacos status check failed; monitor remains active");
        }
    }

    @Override public void stop() { close(); }
    @Override public boolean isRunning() { return running; }
    @Override public int getPhase() { return Integer.MAX_VALUE - 100; }

    @Override
    public synchronized void close() {
        if (closed) { return; }
        closed = true;
        running = false;
        Runnable registration = publicationRegistration;
        publicationRegistration = () -> { };
        registration.run();
        monitor.shutdownNow();
        try { source.close(); }
        finally { subscriptions.close(); }
        try { monitor.awaitTermination(5, TimeUnit.SECONDS); }
        catch (InterruptedException exception) { Thread.currentThread().interrupt(); }
    }
}
