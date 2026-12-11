package com.pppp.argusgate.core.invoker.dubbo;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import com.pppp.argusgate.core.error.GatewayErrorCode;
import com.pppp.argusgate.core.invoker.UpstreamCallException;
import com.pppp.argusgate.core.registry.UpstreamInstance;
import com.pppp.argusgate.core.resilience.AttemptFailureKind;
import com.pppp.argusgate.model.route.UpstreamTarget;
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.config.ReferenceConfig;
import org.apache.dubbo.config.RegistryConfig;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.rpc.service.GenericService;

/**
 * Owns bounded, single-flight direct References keyed by the fixed attempt timeout. Callers hold
 * a lease: retirement and eviction wait for the last lease, while shutdown may force close after
 * its drain deadline. Entries move through CREATING (one factory call, waiters reserved), ACTIVE
 * (leases may be granted), RETIRED (only eligible old-snapshot leases may be granted), CLOSING (detached,
 * physical close in flight), and CLOSED (terminal). Only this cache's monitor protects entry
 * state, lease counts, and the capacity counters; physical closes always run outside that monitor.
 */
public final class DubboReferenceCache implements AutoCloseable {
    public record Key(String service, String interfaceName, String group, String version,
                      String host, int port, int timeoutMillis) {
        public static Key of(UpstreamTarget.Dubbo target, UpstreamInstance instance, Duration attemptTimeout) {
            return new Key(target.serviceName(), target.interfaceName(), target.group(),
                    target.version(), instance.host(), instance.port(), timeoutMillis(attemptTimeout));
        }

        /**
         * Dubbo Reference timeouts are whole milliseconds. Sub-millisecond values become 1 ms,
         * non-integral values round up so a configured timeout is never shortened, and values
         * beyond the int range saturate. The same fixed attempt timeout always yields the same
         * millisecond value, so the cache key is stable across requests and retries.
         */
        static int timeoutMillis(Duration attemptTimeout) {
            if (attemptTimeout == null || attemptTimeout.isZero() || attemptTimeout.isNegative()) {
                return 1;
            }
            long seconds = attemptTimeout.getSeconds();
            if (seconds > Integer.MAX_VALUE / 1000L) {
                return Integer.MAX_VALUE;
            }
            long millis = seconds * 1000L + (attemptTimeout.getNano() + 999_999L) / 1_000_000L;
            return (int) Math.max(1, Math.min(Integer.MAX_VALUE, millis));
        }
    }

    interface Reference extends AutoCloseable {
        GenericService service();
        @Override void close();
    }

    @FunctionalInterface interface Factory { Reference create(Key key); }

    /**
     * Read-only validity view owned by the lifecycle that owns current configuration and discovery
     * state. Implementations must be lock-free and must not throw; the cache reads them only to
     * decide when an entry starts or stops being reusable, never to reject a fixed old snapshot.
     */
    @FunctionalInterface interface Validity {
        Target inspect(Key key);

        record Target(boolean configured, boolean instancePresent, long version) {
            public Target {
                if (version < 0) { throw new IllegalArgumentException("validity version must not be negative"); }
            }
        }
    }

    /** One use of a cached Reference; close is idempotent and triggers cleanup if it was the last. */
    public final class Lease implements AutoCloseable {
        private final Entry entry;
        private final AtomicBoolean released = new AtomicBoolean();

        private Lease(Entry entry) { this.entry = entry; }

        public GenericService service() { return entry.reference.service(); }

        @Override public void close() {
            if (released.compareAndSet(false, true)) { release(entry); }
        }
    }

    private enum State { CREATING, ACTIVE, RETIRED, CLOSING, CLOSED }

    private static final class Entry {
        private final Key key;
        private State state = State.CREATING;
        private Reference reference;
        private int leases;
        private Long retireCutoff;
        private UpstreamCallException failure;

        private Entry(Key key) { this.key = key; }
    }

    private static final Validity ALWAYS_VALID = key -> new Validity.Target(true, true, 0);
    private static final Duration SHUTDOWN_WAIT = Duration.ofSeconds(2);
    private static final Duration SHUTDOWN_GRACE = Duration.ofSeconds(1);

    private final int maximum;
    private final Factory factory;
    private final AutoCloseable model;
    private final long shutdownWaitNanos;
    private final long shutdownGraceNanos;
    private final Map<Key, Entry> entries = new LinkedHashMap<>(16, .75f, true);
    private final AtomicBoolean closed = new AtomicBoolean();
    private Validity validity = ALWAYS_VALID;
    private int closing;
    private int creations;
    private int leases;

    public DubboReferenceCache(int maximum, Duration connectTimeout) {
        if (maximum < 1) { throw new IllegalArgumentException("maximum references must be positive"); }
        this.maximum = maximum;
        this.shutdownWaitNanos = SHUTDOWN_WAIT.toNanos();
        this.shutdownGraceNanos = SHUTDOWN_GRACE.toNanos();
        FrameworkModel framework = new FrameworkModel();
        ApplicationModel application = framework.newApplication();
        ApplicationConfig config = new ApplicationConfig("argusgate-dubbo");
        config.setQosEnable(false);
        application.getApplicationConfigManager().setApplication(config);
        this.model = framework::destroy;
        this.factory = key -> create(application, key, connectTimeout);
    }

    DubboReferenceCache(int maximum, Factory factory) {
        this(maximum, factory, () -> { }, SHUTDOWN_WAIT, SHUTDOWN_GRACE);
    }

    /** Package-local seam for observing model destruction and shortening shutdown tests. */
    DubboReferenceCache(int maximum, Factory factory, AutoCloseable model,
                        Duration shutdownWait, Duration shutdownGrace) {
        this.maximum = maximum;
        this.factory = factory;
        this.model = model;
        this.shutdownWaitNanos = shutdownWait.toNanos();
        this.shutdownGraceNanos = shutdownGrace.toNanos();
        if (shutdownWaitNanos <= 0 || shutdownGraceNanos <= 0) {
            throw new IllegalArgumentException("shutdown budgets must be positive");
        }
    }

    synchronized void validity(Validity validity) {
        this.validity = Objects.requireNonNull(validity);
    }

    /**
     * Acquires one lease for a request fixed on {@code snapshotVersion}. Admission never consults
     * current configuration or discovery to reject that snapshot: a configuration-retired entry
     * grants only versions earlier than its cutoff, while an entry retired only by instance loss
     * grants every caller because the caller's already-selected target is authoritative.
     */
    public Lease acquire(Key key, long snapshotVersion) throws InterruptedException {
        while (true) {
            Entry entry;
            boolean creator = false;
            Reference evicted = null;
            Reference rejectedOrphan = null;
            UpstreamCallException rejected = null;
            synchronized (this) {
                if (closed.get()) { throw unavailable(); }
                entry = entries.get(key);
                if (entry == null) {
                    if (entries.size() + closing >= maximum) {
                        evicted = detachEvictionVictim();
                        if (evicted == null) { throw unavailable(); }
                    } else {
                        entry = new Entry(key);
                        reserve(entry);
                        creations++;
                        entries.put(key, entry);
                        creator = true;
                    }
                } else if (entry.state == State.CREATING) {
                    reserve(entry);
                    try {
                        while (entry.state == State.CREATING) { wait(); }
                    } catch (InterruptedException failure) {
                        if (entry.state == State.CREATING) {
                            unreserve(entry);
                            notifyAll();
                            throw failure;
                        }
                        Thread.currentThread().interrupt();
                    }
                    if (entry.state == State.ACTIVE
                            || (entry.state == State.RETIRED
                                && (grantable(entry, snapshotVersion) || reactivate(entry)))) {
                        return new Lease(entry);
                    }
                    unreserve(entry);
                    rejectedOrphan = detachIdle(entry);
                    notifyAll();
                    rejected = entry.failure != null ? entry.failure : unavailable();
                } else if (entry.state == State.ACTIVE) {
                    reserve(entry);
                    return new Lease(entry);
                } else if (entry.state == State.RETIRED
                        && (grantable(entry, snapshotVersion) || reactivate(entry))) {
                    reserve(entry);
                    return new Lease(entry);
                } else {
                    throw unavailable();
                }
            }
            if (evicted != null) {
                closeDetached(evicted);
                continue;
            }
            if (rejected != null) {
                if (rejectedOrphan != null) { closeDetached(rejectedOrphan); }
                throw rejected;
            }
            if (creator) {
                return createAndPublish(key, entry, snapshotVersion);
            }
        }
    }

    /**
     * Reconciles completed entries against current validity. Called only by the lifecycle worker,
     * never by a publication or discovery callback. Invalid entries are marked retired and close
     * once idle; a route or instance that becomes valid again may cancel the retirement.
     */
    public void reconcile() {
        if (closed.get()) { return; }
        List<Reference> idle = new ArrayList<>();
        synchronized (this) {
            if (closed.get()) { return; }
            Iterator<Map.Entry<Key, Entry>> iterator = entries.entrySet().iterator();
            while (iterator.hasNext()) {
                Entry entry = iterator.next().getValue();
                if (entry.state != State.ACTIVE && entry.state != State.RETIRED) { continue; }
                Validity.Target target = validity.inspect(entry.key);
                if (target.configured() && target.instancePresent()) {
                    entry.state = State.ACTIVE;
                    entry.retireCutoff = null;
                    continue;
                }
                entry.state = State.RETIRED;
                entry.retireCutoff = target.configured() ? null : target.version();
                if (entry.leases == 0) {
                    iterator.remove();
                    entry.state = State.CLOSING;
                    closing++;
                    idle.add(entry.reference);
                }
            }
            notifyAll();
        }
        idle.forEach(this::closeDetached);
    }

    private Lease createAndPublish(Key key, Entry entry, long snapshotVersion) {
        Reference reference;
        try {
            reference = factory.create(key);
        } catch (Throwable failure) {
            failCreation(entry);
            throw safeFailure();
        }
        Reference discard = null;
        boolean granted;
        synchronized (this) {
            creations--;
            if (closed.get() || entry.state != State.CREATING || entries.get(key) != entry) {
                entry.state = State.CLOSED;
                entries.remove(key, entry);
                unreserve(entry);
                closing++;
                discard = reference;
                granted = false;
            } else {
                Validity.Target target = validity.inspect(key);
                entry.reference = reference;
                if (target.configured() && target.instancePresent()) {
                    entry.state = State.ACTIVE;
                } else {
                    entry.state = State.RETIRED;
                    entry.retireCutoff = target.configured() ? null : target.version();
                }
                granted = entry.state == State.ACTIVE
                        || (entry.state == State.RETIRED && grantable(entry, snapshotVersion));
                if (!granted) { unreserve(entry); }
            }
            notifyAll();
        }
        if (discard != null) {
            closeDetached(discard);
            throw unavailable();
        }
        if (!granted) {
            Reference orphan;
            synchronized (this) {
                orphan = detachIdle(entry);
                notifyAll();
            }
            if (orphan != null) { closeDetached(orphan); }
            throw unavailable();
        }
        return new Lease(entry);
    }

    private void failCreation(Entry entry) {
        synchronized (this) {
            creations--;
            entries.remove(entry.key, entry);
            entry.state = State.CLOSED;
            entry.failure = safeFailure();
            unreserve(entry);
            notifyAll();
        }
    }

    /** Configuration retirement denies snapshots at or after the cutoff; snapshot 0 means open. */
    private static boolean grantable(Entry entry, long snapshotVersion) {
        return entry.retireCutoff == null || snapshotVersion < entry.retireCutoff;
    }

    /** Re-validates a retired entry under the monitor; current state may only restore usability. */
    private boolean reactivate(Entry entry) {
        Validity.Target target = validity.inspect(entry.key);
        if (target.configured() && target.instancePresent()) {
            entry.state = State.ACTIVE;
            entry.retireCutoff = null;
            return true;
        }
        return false;
    }

    /** Detaches a zero-lease retired entry; the caller closes the returned Reference outside. */
    private Reference detachIdle(Entry entry) {
        if (entry.state != State.RETIRED || entry.leases != 0) { return null; }
        entries.remove(entry.key, entry);
        entry.state = State.CLOSING;
        closing++;
        return entry.reference;
    }

    /** Detaches the least recently used complete entry without leases; close happens outside. */
    private Reference detachEvictionVictim() {
        Iterator<Map.Entry<Key, Entry>> iterator = entries.entrySet().iterator();
        while (iterator.hasNext()) {
            Entry candidate = iterator.next().getValue();
            if (candidate.state != State.ACTIVE && candidate.state != State.RETIRED) { continue; }
            if (candidate.leases != 0) { continue; }
            iterator.remove();
            candidate.state = State.CLOSING;
            closing++;
            return candidate.reference;
        }
        return null;
    }

    private void release(Entry entry) {
        Reference idle = null;
        synchronized (this) {
            unreserve(entry);
            idle = detachIdle(entry);
            notifyAll();
        }
        if (idle != null) { closeDetached(idle); }
    }

    private void reserve(Entry entry) {
        entry.leases++;
        leases++;
    }

    private void unreserve(Entry entry) {
        entry.leases--;
        leases--;
    }

    private void closeDetached(Reference reference) {
        try {
            safeClose(reference);
        } finally {
            synchronized (this) {
                closing--;
                notifyAll();
            }
        }
    }

    private static void safeClose(Reference reference) {
        if (reference == null) { return; }
        try { reference.close(); } catch (RuntimeException ignored) { }
    }

    private static UpstreamCallException safeFailure() {
        return new UpstreamCallException(GatewayErrorCode.BAD_GATEWAY, false, false, AttemptFailureKind.CONNECT_FAILURE);
    }

    private static UpstreamCallException unavailable() {
        return DubboCallExecutor.unavailable();
    }

    private static Reference create(ApplicationModel application, Key key, Duration connectTimeout) {
        ReferenceConfig<GenericService> config = new ReferenceConfig<>(application.getDefaultModule());
        config.setInterface(key.interfaceName());
        config.setGeneric("true");
        config.setInjvm(false);
        config.setScope("remote");
        config.setRegistry(new RegistryConfig(RegistryConfig.NO_AVAILABLE));
        config.setGroup(key.group());
        config.setVersion(key.version());
        config.setCluster("failfast");
        config.setRetries(0);
        config.setTimeout(key.timeoutMillis());
        config.setCheck(false);
        String host = key.host().contains(":") ? "[" + key.host() + "]" : key.host();
        config.setUrl("dubbo://" + host + ":" + key.port() + "/" + key.interfaceName());
        config.setParameters(Map.of("connect.timeout", Long.toString(connectTimeout.toMillis()),
                "retries", "0", "reconnect", "false"));
        try {
            GenericService service = config.get();
            return new Reference() {
                public GenericService service() { return service; }
                public void close() { config.destroy(); }
            };
        } catch (Throwable failure) {
            config.destroy();
            throw failure;
        }
    }

    /**
     * Stops admission, fails creators and waiters, and shares a two-second drain deadline across
     * leases, creations, and detached closes. One additional second covers forced closes and model
     * destruction, including detached closes that finish during this cleanup grace. Both deadlines
     * start here, not when the daemon gets scheduled. If a close or destruction outlasts the grace,
     * the caller logs and returns without interrupting the daemon; admission remains closed and the
     * daemon continues cleanup. Only an overdue detached close permits forced model destruction
     * while that close is still running. Late creations are discarded and late leases only release
     * their reservation. No physical close or model destruction runs under the cache monitor.
     */
    @Override public void close() {
        if (!closed.compareAndSet(false, true)) { return; }
        long drainDeadline = System.nanoTime() + shutdownWaitNanos;
        long completionDeadline = drainDeadline + shutdownGraceNanos;
        AtomicBoolean detachedCloseTimedOut = new AtomicBoolean();
        Thread closer = new Thread(() -> {
            List<Reference> references = new ArrayList<>();
            synchronized (this) {
                for (Entry entry : entries.values()) {
                    if (entry.state == State.CREATING) {
                        entry.state = State.CLOSED;
                        entry.failure = unavailable();
                    }
                }
                notifyAll();
                awaitUnderLock(() -> leases == 0 && creations == 0, drainDeadline);
                for (Entry entry : entries.values()) {
                    if (entry.reference != null) {
                        entry.state = State.CLOSING;
                        closing++;
                        references.add(entry.reference);
                    }
                }
                entries.clear();
                notifyAll();
            }
            references.forEach(this::closeDetached);
            synchronized (this) {
                awaitUnderLock(() -> closing == 0, drainDeadline);
                // Existing physical closes may use the remaining grace, never a fresh drain budget.
                awaitUnderLock(() -> closing == 0, completionDeadline);
                detachedCloseTimedOut.set(closing != 0);
            }
            try { model.close(); } catch (Exception ignored) { }
        }, "argusgate-dubbo-reference-close");
        closer.setDaemon(true);
        closer.start();
        try {
            while (closer.isAlive()) {
                long remaining = completionDeadline - System.nanoTime();
                if (remaining <= 0) { break; }
                TimeUnit.NANOSECONDS.timedJoin(closer, remaining);
            }
            if (closer.isAlive() || detachedCloseTimedOut.get()) {
                org.slf4j.LoggerFactory.getLogger(DubboReferenceCache.class).warn("Dubbo references shutdown timed out");
            }
        } catch (InterruptedException failure) { Thread.currentThread().interrupt(); }
    }

    private void awaitUnderLock(BooleanSupplier condition, long deadline) {
        while (!condition.getAsBoolean()) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) { return; }
            try {
                TimeUnit.NANOSECONDS.timedWait(this, remaining);
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }
}
