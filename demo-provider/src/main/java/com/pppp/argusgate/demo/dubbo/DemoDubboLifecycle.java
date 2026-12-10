package com.pppp.argusgate.demo.dubbo;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.context.SmartLifecycle;

/** Serializes demo startup/shutdown and owns the ordered lifecycle of its two adapters. */
public final class DemoDubboLifecycle implements SmartLifecycle, DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(DemoDubboLifecycle.class);

    private final DemoDubboServiceExport service;
    private final DemoDubboRegistration registration;
    private boolean running;
    private boolean closed;

    DemoDubboLifecycle(DemoDubboServiceExport service, DemoDubboRegistration registration) {
        this.service = service;
        this.registration = registration;
    }

    @Override
    public synchronized void start() {
        if (closed || running) {
            return;
        }
        try {
            int port = service.export();
            registration.register(port);
            running = true;
            log.info("Demo Dubbo registration ready port={}", port);
        } catch (Exception ignored) {
            stop();
            // Neither Nacos credentials nor arbitrary SDK exception text may escape.
            throw new IllegalStateException("Demo Dubbo startup failed; resources released");
        }
    }

    @Override
    public synchronized void stop() {
        if (closed) {
            return;
        }
        closed = true;
        running = false;
        registration.deregister();
        try {
            service.close();
        } catch (Exception ignored) {
            log.warn("Demo Dubbo service cleanup failed; closing naming client");
        } finally {
            registration.closeClient();
        }
    }

    @Override
    public synchronized boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        // Start before Boot's HTTP server lifecycle so /echo cannot pass health checks early.
        return 0;
    }

    @Override
    public void destroy() {
        stop();
    }
}
