package com.pppp.argusgate.core.lifecycle;

import com.pppp.argusgate.core.invoker.dubbo.DubboCallExecutor;
import com.pppp.argusgate.core.invoker.dubbo.DubboReferenceCache;
import com.pppp.argusgate.core.invoker.dubbo.DubboReferenceLifecycle;
import org.springframework.context.SmartLifecycle;

/** Orders Dubbo resource shutdown after request drain and before Nacos/Redis shutdown. */
public final class DubboShutdownLifecycle implements SmartLifecycle {
    private final DubboCallExecutor executor;
    private final DubboReferenceLifecycle references;
    private final DubboReferenceCache cache;
    private volatile boolean running;
    public DubboShutdownLifecycle(DubboCallExecutor executor, DubboReferenceLifecycle references,
                                  DubboReferenceCache cache) {
        this.executor = executor; this.references = references; this.cache = cache;
    }
    @Override public void start() { running = true; }
    @Override public synchronized void stop() {
        if (!running) { return; }
        running = false;
        try { executor.close(); }
        finally { try { references.close(); } finally { cache.close(); } }
    }
    @Override public boolean isRunning() { return running; }
    @Override public int getPhase() { return Integer.MAX_VALUE - 50; }
}
