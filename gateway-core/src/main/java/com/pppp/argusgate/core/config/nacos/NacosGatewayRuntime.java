package com.pppp.argusgate.core.config.nacos;

import java.time.Instant;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import com.pppp.argusgate.core.config.GatewayConfigStore;
import com.pppp.argusgate.core.dependency.Dependency;
import com.pppp.argusgate.core.dependency.DependencyState;
import com.pppp.argusgate.core.dependency.DependencyStateRegistry;
import com.pppp.argusgate.core.observability.ObservationHandle;
import com.pppp.argusgate.core.registry.ServiceSubscriptionCoordinator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

public final class NacosGatewayRuntime implements SmartLifecycle, AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(NacosGatewayRuntime.class);
    private final NacosConfigSource source;
    private final GatewayConfigStore store;
    private final ServiceSubscriptionCoordinator subscriptions;
    private final DependencyStateRegistry dependencies;
    private final ScheduledThreadPoolExecutor monitor;
    private volatile boolean running;
    private boolean closed;
    private volatile boolean monitorFailureLogged;
    private ObservationHandle publicationRegistration = () -> { };

    public NacosGatewayRuntime(NacosConfigSource source, GatewayConfigStore store,
                              ServiceSubscriptionCoordinator subscriptions,
                              DependencyStateRegistry dependencies) {
        this.source = source;
        this.store = store;
        this.subscriptions = subscriptions;
        this.dependencies = dependencies;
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
            dependencies.update(Dependency.NACOS_CONFIG, DependencyState.UP, source.lastSuccessfulSync());
            updateDiscoveryState(false);
            monitor.scheduleWithFixedDelay(this::checkConnectionsOnce, 0, 1, TimeUnit.SECONDS);
            running = true;
        } catch (RuntimeException exception) {
            close();
            throw exception;
        }
    }

    void checkConnectionsOnce() {
        boolean failed = false;
        boolean configFailed = false;
        try {
            source.checkConnection();
        } catch (RuntimeException exception) {
            failed = true;
            configFailed = true;
        }
        updateConfigState(configFailed);
        boolean discoveryFailed = false;
        try {
            subscriptions.checkConnection();
        } catch (RuntimeException exception) {
            failed = true;
            discoveryFailed = true;
        }
        updateDiscoveryState(discoveryFailed);
        if (!failed) {
            monitorFailureLogged = false;
        } else if (!monitorFailureLogged) {
            monitorFailureLogged = true;
            LOG.warn("nacos status check failed; monitor remains active");
        }
    }

    private void updateConfigState(boolean checkFailed) {
        Boolean connected = checkFailed ? Boolean.FALSE : source.connected();
        DependencyState state = Boolean.TRUE.equals(connected) ? DependencyState.UP : DependencyState.DEGRADED;
        dependencies.update(Dependency.NACOS_CONFIG, state, source.lastSuccessfulSync());
    }

    private void updateDiscoveryState(boolean checkFailed) {
        Boolean connected = checkFailed ? Boolean.FALSE : subscriptions.connected();
        Instant lastSuccess = subscriptions.lastSuccessfulSync();
        DependencyState state;
        if (Boolean.TRUE.equals(connected) && !subscriptions.degraded()) {
            state = DependencyState.UP;
        } else if (lastSuccess == null) {
            state = DependencyState.DOWN;
        } else {
            state = DependencyState.DEGRADED;
        }
        dependencies.update(Dependency.NACOS_DISCOVERY, state, lastSuccess);
    }

    @Override public void stop() { close(); }
    @Override public boolean isRunning() { return running; }
    @Override public int getPhase() { return Integer.MAX_VALUE - 100; }

    @Override
    public synchronized void close() {
        if (closed) { return; }
        closed = true;
        running = false;
        ObservationHandle registration = publicationRegistration;
        publicationRegistration = () -> { };
        registration.close();
        monitor.shutdownNow();
        try { source.close(); }
        finally { subscriptions.close(); }
        try { monitor.awaitTermination(5, TimeUnit.SECONDS); }
        catch (InterruptedException exception) { Thread.currentThread().interrupt(); }
    }
}
