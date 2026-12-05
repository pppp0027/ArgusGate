package com.pppp.argusgate.core.config;

import java.time.Clock;
import java.util.concurrent.atomic.AtomicReference;

import com.pppp.argusgate.model.config.GatewayConfigCandidate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class GatewayConfigStore {

    private static final Logger LOG = LoggerFactory.getLogger(GatewayConfigStore.class);
    private final GatewayConfigCompiler compiler;
    private final AtomicReference<GatewayConfigSnapshot> current;

    public GatewayConfigStore(GatewayConfigCandidate initial, Clock clock) {
        compiler = new GatewayConfigCompiler(clock);
        GatewayConfigSnapshot snapshot;
        try {
            snapshot = compiler.compile(initial, 1);
        } catch (IllegalArgumentException exception) {
            LOG.warn("config update failed currentVersion=0 reason={}", exception.getMessage());
            throw exception;
        }
        current = new AtomicReference<>(snapshot);
        logSuccess(0, snapshot);
    }

    public GatewayConfigSnapshot current() {
        return current.get();
    }

    public synchronized GatewayConfigUpdateResult update(GatewayConfigCandidate candidate) {
        GatewayConfigSnapshot previous = current.get();
        GatewayConfigSnapshot next;
        try {
            if (previous.version() == Long.MAX_VALUE) {
                throw new IllegalArgumentException("config.version is exhausted");
            }
            next = compiler.compile(candidate, previous.version() + 1);
        } catch (IllegalArgumentException exception) {
            LOG.warn("config update failed currentVersion={} reason={}", previous.version(), exception.getMessage());
            throw exception;
        }
        current.set(next);
        logSuccess(previous.version(), next);
        return new GatewayConfigUpdateResult(previous.version(), next.version(), next.routeCount(), next.keyCount());
    }

    private static void logSuccess(long oldVersion, GatewayConfigSnapshot snapshot) {
        LOG.info("config update succeeded oldVersion={} newVersion={} routeCount={} keyCount={}",
                oldVersion, snapshot.version(), snapshot.routeCount(), snapshot.keyCount());
    }
}
