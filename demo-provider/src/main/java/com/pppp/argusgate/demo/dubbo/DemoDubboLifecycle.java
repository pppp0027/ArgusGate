package com.pppp.argusgate.demo.dubbo;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.context.SmartLifecycle;

/** Owns only the ordered export and unexport of the demo Dubbo service. */
public final class DemoDubboLifecycle implements SmartLifecycle, DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(DemoDubboLifecycle.class);

    private final DemoDubboServiceExport service;
    private boolean running;
    private boolean closed;

    DemoDubboLifecycle(DemoDubboServiceExport service) {
        this.service = service;
    }

    @Override
    public synchronized void start() {
        if (closed || running) {
            return;
        }
        try {
            int port = service.export();
            running = true;
            log.info("Demo Dubbo export ready port={}", port);
        } catch (Exception ignored) {
            stop();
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
        try {
            service.close();
        } catch (Exception ignored) {
            log.warn("Demo Dubbo service cleanup failed");
        }
    }

    @Override
    public synchronized boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        // Export before Ready; the SDK's higher stop phase deregisters before unexport.
        return 0;
    }

    @Override
    public void destroy() {
        stop();
    }
}
