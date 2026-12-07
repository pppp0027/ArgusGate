package com.pppp.argusgate.core.config;

import java.time.Clock;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import com.pppp.argusgate.model.config.GatewayConfigCandidate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class GatewayConfigStore {

    private static final Logger LOG = LoggerFactory.getLogger(GatewayConfigStore.class);
    private final GatewayConfigCompiler compiler;
    private final AtomicReference<GatewayConfigSnapshot> current;
    private final List<Consumer<GatewayConfigSnapshot>> reconciliationListeners = new CopyOnWriteArrayList<>();
    private final List<Consumer<GatewayConfigSnapshot>> publicationListeners = new CopyOnWriteArrayList<>();
    private final List<UpdateListener> updateListeners = new CopyOnWriteArrayList<>();

    /** Metric-only view of update outcomes; never called for the initial snapshot. */
    @FunctionalInterface
    public interface UpdateListener {
        void update(String source, boolean success);
    }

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

    /**
     * Lock-free snapshot read. Reconciliation runs before {@code current.set(next)}, so any
     * reader that observes a new snapshot is guaranteed to see its reconciled runtime state;
     * slow compilation, reconciliation, logging, or observers never block snapshot reads.
     */
    public GatewayConfigSnapshot current() {
        return current.get();
    }

    /**
     * Registers runtime state reconciliation that must finish before requests can observe a new
     * snapshot. Ordinary notifications belong in {@link #onPublish(Consumer)} instead.
     */
    public synchronized Runnable onReconcile(Consumer<GatewayConfigSnapshot> listener) {
        Consumer<GatewayConfigSnapshot> checked = Objects.requireNonNull(listener);
        reconciliationListeners.add(checked);
        notifyListener(checked, current.get());
        return () -> reconciliationListeners.remove(checked);
    }

    /**
     * Observes the initial snapshot and committed updates in publication order, after the new
     * snapshot is published. A slow observer may delay the next update, but never snapshot reads.
     */
    public synchronized Runnable onPublish(Consumer<GatewayConfigSnapshot> listener) {
        Consumer<GatewayConfigSnapshot> checked = Objects.requireNonNull(listener);
        publicationListeners.add(checked);
        notifyListener(checked, current.get());
        return () -> publicationListeners.remove(checked);
    }

    /** Observes committed update outcomes; the initial snapshot is not an update. */
    public Runnable onUpdate(UpdateListener listener) {
        UpdateListener checked = Objects.requireNonNull(listener);
        updateListeners.add(checked);
        return () -> updateListeners.remove(checked);
    }

    /** Reports a candidate rejected before it reached the store (for example a JSON parse error). */
    public void reportRejectedUpdate(String source) {
        notifyUpdate(source, false);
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
            notifyUpdate(origin == null ? previous.origin().source() : origin.source(), false);
            throw exception;
        }
        // Reconcile runtime state before publishing next so readers never observe an unreconciled
        // snapshot while remaining lock-free on current().
        for (Consumer<GatewayConfigSnapshot> listener : reconciliationListeners) {
            notifyListener(listener, next);
        }
        current.set(next);
        notifyPublication(next);
        logSuccess(previous.version(), next);
        notifyUpdate(next.origin().source(), true);
        return new GatewayConfigUpdateResult(previous.version(), next.version(), next.routeCount(), next.keyCount());
    }

    private void notifyUpdate(String source, boolean success) {
        for (UpdateListener listener : updateListeners) {
            try {
                listener.update(source, success);
            } catch (RuntimeException exception) {
                // Metrics must not change the publication outcome or be reported as a rollback.
                LOG.warn("config update listener failed source={} success={}", source, success);
            }
        }
    }

    private void notifyPublication(GatewayConfigSnapshot snapshot) {
        for (Consumer<GatewayConfigSnapshot> listener : publicationListeners) {
            notifyListener(listener, snapshot);
        }
    }

    private static void notifyListener(Consumer<GatewayConfigSnapshot> listener, GatewayConfigSnapshot snapshot) {
        try {
            listener.accept(snapshot);
        } catch (RuntimeException exception) {
            // Publication has committed. No listener may report a configuration rollback.
            LOG.warn("config publication listener failed configVersion={}", snapshot.version());
        }
    }

    private static void logSuccess(long oldVersion, GatewayConfigSnapshot snapshot) {
        LOG.info("config update succeeded oldVersion={} newVersion={} configVersion={} source={} revision={} routeCount={} keyCount={}",
                oldVersion, snapshot.version(), snapshot.version(), snapshot.origin().source(),
                snapshot.origin().revision().substring(0, 12), snapshot.routeCount(), snapshot.keyCount());
    }
}
