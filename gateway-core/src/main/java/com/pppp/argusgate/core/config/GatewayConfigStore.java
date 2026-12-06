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
    private java.util.function.Consumer<GatewayConfigSnapshot> publicationListener = ignored -> { };

    public GatewayConfigStore(GatewayConfigCandidate initial, Clock clock) {
        this(initial, clock, new GatewayConfigCapabilities(false, false), null);
    }

    public GatewayConfigStore(GatewayConfigCandidate initial, Clock clock, boolean discoveryEnabled,
                              GatewayConfigOrigin origin) {
        this(initial, clock, new GatewayConfigCapabilities(discoveryEnabled, false), origin);
    }

    public GatewayConfigStore(GatewayConfigCandidate initial, Clock clock, GatewayConfigCapabilities capabilities,
                              GatewayConfigOrigin origin) {
        compiler = new GatewayConfigCompiler(clock, capabilities);
        GatewayConfigSnapshot snapshot;
        try {
            snapshot = compiler.compile(initial, 1, origin);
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

    public synchronized void onPublish(java.util.function.Consumer<GatewayConfigSnapshot> listener) {
        publicationListener = java.util.Objects.requireNonNull(listener);
        notifyPublication(current.get());
    }

    public synchronized GatewayConfigUpdateResult update(GatewayConfigCandidate candidate) {
        return update(candidate, null);
    }

    public synchronized GatewayConfigUpdateResult update(GatewayConfigCandidate candidate, GatewayConfigOrigin origin) {
        GatewayConfigSnapshot previous = current.get();
        GatewayConfigSnapshot next;
        try {
            if (previous.version() == Long.MAX_VALUE) {
                throw new IllegalArgumentException("config.version is exhausted");
            }
            next = compiler.compile(candidate, previous.version() + 1, origin);
        } catch (IllegalArgumentException exception) {
            LOG.warn("config update failed currentVersion={} reason={}", previous.version(), exception.getMessage());
            throw exception;
        }
        current.set(next);
        logSuccess(previous.version(), next);
        notifyPublication(next);
        return new GatewayConfigUpdateResult(previous.version(), next.version(), next.routeCount(), next.keyCount());
    }

    private void notifyPublication(GatewayConfigSnapshot snapshot) {
        try {
            publicationListener.accept(snapshot);
        } catch (RuntimeException exception) {
            // Publication has committed. Subscription recovery must not report a configuration rollback.
            LOG.warn("config subscription coordination deferred configVersion={}", snapshot.version());
        }
    }

    private static void logSuccess(long oldVersion, GatewayConfigSnapshot snapshot) {
        LOG.info("config update succeeded oldVersion={} newVersion={} configVersion={} source={} revision={} routeCount={} keyCount={}",
                oldVersion, snapshot.version(), snapshot.version(), snapshot.origin().source(),
                snapshot.origin().revision().substring(0, 12), snapshot.routeCount(), snapshot.keyCount());
    }
}
