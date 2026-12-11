package com.pppp.argusgate.core.config;

import java.time.Clock;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

import com.pppp.argusgate.core.observability.ObservationHandle;
import com.pppp.argusgate.model.config.GatewayConfigCandidate;
import com.pppp.argusgate.model.config.GatewayConfigCapabilities;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class GatewayConfigStore {

    private static final Logger LOG = LoggerFactory.getLogger(GatewayConfigStore.class);
    private final GatewayConfigCompiler compiler;
    private final AtomicReference<GatewayConfigSnapshot> current;
    private final List<VersionedSnapshotListener> reconciliationListeners = new CopyOnWriteArrayList<>();
    private final List<VersionedSnapshotListener> publicationListeners = new CopyOnWriteArrayList<>();
    private final List<UpdateRegistration> updateListeners = new CopyOnWriteArrayList<>();
    private final ReentrantLock compilationLock = new ReentrantLock();
    private final ReentrantLock publicationLock = new ReentrantLock();
    private final Condition publicationTurn = publicationLock.newCondition();
    private GatewayConfigSnapshot lastCompiled;
    private long nextPublicationVersion;
    private boolean publishing;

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
        lastCompiled = snapshot;
        nextPublicationVersion = snapshot.version() + 1;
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
     * Registers a pre-publication reconciliation hook. The hook runs before a new snapshot is
     * published, in version order, and its initial callback is ordered with concurrent updates.
     * Hooks are not metric observers: they participate in the update protocol and must finish
     * before requests can observe the reconciled snapshot.
     */
    public ObservationHandle onReconcile(Consumer<GatewayConfigSnapshot> listener) {
        VersionedSnapshotListener registration = new VersionedSnapshotListener(Objects.requireNonNull(listener));
        GatewayConfigSnapshot initial;
        publicationLock.lock();
        try {
            awaitNoPublication();
            reconciliationListeners.add(registration);
            initial = current.get();
        } finally {
            publicationLock.unlock();
        }
        registration.accept(initial);
        return () -> {
            reconciliationListeners.remove(registration);
            registration.close();
        };
    }

    /**
     * Observes the initial snapshot and committed updates in publication order. The initial
     * snapshot is delivered outside store locks; concurrent publication is applied at most once
     * per version and never before an older snapshot.
     */
    public ObservationHandle onPublish(Consumer<GatewayConfigSnapshot> listener) {
        VersionedSnapshotListener registration = new VersionedSnapshotListener(Objects.requireNonNull(listener));
        GatewayConfigSnapshot initial;
        publicationLock.lock();
        try {
            awaitNoPublication();
            publicationListeners.add(registration);
            initial = current.get();
        } finally {
            publicationLock.unlock();
        }
        registration.accept(initial);
        return () -> {
            publicationListeners.remove(registration);
            registration.close();
        };
    }

    /** Observes committed update outcomes; the initial snapshot is not an update. */
    public ObservationHandle onUpdate(UpdateListener listener) {
        UpdateRegistration registration = new UpdateRegistration(Objects.requireNonNull(listener));
        publicationLock.lock();
        try {
            awaitNoPublication();
            updateListeners.add(registration);
        } finally {
            publicationLock.unlock();
        }
        return () -> {
            updateListeners.remove(registration);
            registration.close();
        };
    }

    /** Reports a candidate rejected before it reached the store (for example a JSON parse error). */
    public void reportRejectedUpdate(String source) {
        notifyUpdate(source, false);
    }

    public GatewayConfigUpdateResult update(GatewayConfigCandidate candidate) {
        return update(candidate, null);
    }

    public GatewayConfigUpdateResult update(GatewayConfigCandidate candidate, GatewayConfigOrigin origin) {
        GatewayConfigSnapshot previous;
        GatewayConfigSnapshot next = null;
        IllegalArgumentException failure = null;
        String failureSource = null;

        compilationLock.lock();
        try {
            previous = lastCompiled;
            try {
                if (previous.version() == Long.MAX_VALUE) {
                    throw new IllegalArgumentException("config.version is exhausted");
                }
                next = compiler.compile(candidate, previous.version() + 1, origin);
                lastCompiled = next;
            } catch (IllegalArgumentException exception) {
                failure = exception;
                failureSource = origin == null ? previous.origin().source() : origin.source();
            }
        } finally {
            compilationLock.unlock();
        }

        if (next == null) {
            LOG.warn("config update failed currentVersion={} reason={}", previous.version(), failure.getMessage());
            notifyUpdate(failureSource, false);
            throw failure;
        }

        long ticket = next.version();
        publicationLock.lock();
        try {
            while (publishing || nextPublicationVersion != ticket) {
                publicationTurn.awaitUninterruptibly();
            }
            publishing = true;
        } finally {
            publicationLock.unlock();
        }

        try {
            // Reconcile runtime state before publishing next so readers never observe an
            // unreconciled snapshot while remaining lock-free on current().
            for (VersionedSnapshotListener listener : reconciliationListeners) {
                listener.accept(next);
            }
            current.set(next);
            for (VersionedSnapshotListener listener : publicationListeners) {
                listener.accept(next);
            }
            logSuccess(previous.version(), next);
            notifyUpdate(next.origin().source(), true);
        } finally {
            publicationLock.lock();
            try {
                publishing = false;
                nextPublicationVersion = ticket + 1;
                publicationTurn.signalAll();
            } finally {
                publicationLock.unlock();
            }
        }
        return new GatewayConfigUpdateResult(previous.version(), next.version(), next.routeCount(), next.keyCount());
    }

    private void awaitNoPublication() {
        while (publishing) {
            publicationTurn.awaitUninterruptibly();
        }
    }

    private void notifyUpdate(String source, boolean success) {
        for (UpdateRegistration listener : updateListeners) {
            listener.update(source, success);
        }
    }

    private static void logSuccess(long oldVersion, GatewayConfigSnapshot snapshot) {
        LOG.info("config update succeeded oldVersion={} newVersion={} configVersion={} source={} revision={} routeCount={} keyCount={}",
                oldVersion, snapshot.version(), snapshot.version(), snapshot.origin().source(),
                snapshot.origin().revision().substring(0, 12), snapshot.routeCount(), snapshot.keyCount());
    }

    /**
     * Delivers a snapshot stream in increasing versions, at most once per version. The listener
     * lock serializes the initial registration callback with a concurrent publication of the same
     * listener; it is not the store's publication lock.
     */
    private static final class VersionedSnapshotListener {

        private final Consumer<GatewayConfigSnapshot> listener;
        private final Object lock = new Object();
        private long deliveredVersion;
        private boolean active = true;

        private VersionedSnapshotListener(Consumer<GatewayConfigSnapshot> listener) {
            this.listener = listener;
        }

        private void accept(GatewayConfigSnapshot snapshot) {
            synchronized (lock) {
                if (!active || snapshot.version() <= deliveredVersion) {
                    return;
                }
                deliveredVersion = snapshot.version();
                try {
                    listener.accept(snapshot);
                } catch (RuntimeException exception) {
                    // Publication has committed. No listener may report a configuration rollback.
                    LOG.warn("config snapshot listener failed configVersion={}", snapshot.version());
                }
            }
        }

        private void close() {
            synchronized (lock) {
                active = false;
            }
        }
    }

    private static final class UpdateRegistration {

        private final UpdateListener listener;
        private final Object lock = new Object();
        private boolean active = true;

        private UpdateRegistration(UpdateListener listener) {
            this.listener = listener;
        }

        private void update(String source, boolean success) {
            synchronized (lock) {
                if (!active) {
                    return;
                }
                try {
                    listener.update(source, success);
                } catch (RuntimeException exception) {
                    // Metrics must not change the publication outcome or be reported as a rollback.
                    LOG.warn("config update listener failed source={} success={}", source, success);
                }
            }
        }

        private void close() {
            synchronized (lock) {
                active = false;
            }
        }
    }
}
