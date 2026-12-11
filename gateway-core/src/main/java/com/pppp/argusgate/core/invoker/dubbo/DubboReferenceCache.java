package com.pppp.argusgate.core.invoker.dubbo;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Owns single-flight, bounded direct References, their lease counts and retirement linearization.
 *
 * <p>Entry states, all transitions under the cache monitor:
 * <ul>
 *   <li>CREATING: the creation future is incomplete; every waiter has already reserved a lease
 *       before it starts waiting, so a late waiter or abandonment cannot lose the count.</li>
 *   <li>READY: creation completed; acquires only add leases.</li>
 *   <li>RETIRED: reconcile marked the key invalid. Route retirement carries the config version at
 *       which the key stopped being valid; instance retirement carries no version because the
 *       attempt's resolved target is authoritative. Retired entries keep serving requests whose
 *       fixed snapshot predates the invalidation but stop accepting newer snapshots.</li>
 *   <li>CLOSING: removed from the map and counted in {@code closing}; physical close runs outside
 *       the monitor.</li>
 *   <li>CLOSED: physical close finished; this generation can never issue another lease.</li>
 * </ul>
 *
 * <p>Physical close happens exactly once, never under the monitor, and only after the last lease
 * of a retired or evicted entry is released, or as a bounded force close during shutdown.
 */
public final class DubboReferenceCache implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(DubboReferenceCache.class);
    private static final long SHUTDOWN_WAIT_NANOS = TimeUnit.SECONDS.toNanos(2);

    public record Key(String service, String interfaceName, String group, String version,
                      String host, int port, int timeoutMillis) {
        public static Key of(UpstreamTarget.Dubbo target, UpstreamInstance instance, Duration attemptTimeout) {
            return new Key(target.serviceName(), target.interfaceName(), target.group(),
                    target.version(), instance.host(), instance.port(), timeoutMillis(attemptTimeout));
        }

        /**
         * Whole milliseconds rounded up, so the same fixed attempt timeout always produces the same
         * cache key. Values below 1ms become 1ms; values beyond Integer.MAX_VALUE are capped.
         */
        static int timeoutMillis(Duration timeout) {
            if (timeout == null || timeout.isZero() || timeout.isNegative()) {
                throw new IllegalArgumentException("reference timeout must be positive");
            }
            long nanos;
            try {
                nanos = timeout.toNanos();
            } catch (ArithmeticException overflow) {
                return Integer.MAX_VALUE;
            }
            long millis = nanos / 1_000_000 + (nanos % 1_000_000 == 0 ? 0 : 1);
            return (int) Math.min(Integer.MAX_VALUE, Math.max(1, millis));
        }
    }

    interface Reference extends AutoCloseable {
        GenericService service();
        @Override void close();
    }

    @FunctionalInterface interface Factory { Reference create(Key key); }

    /** One use of a cached Reference. Close is idempotent; retirement waits for the last lease. */
    public final class Lease implements AutoCloseable {
        private final Entry entry;
        private final GenericService service;
        private final AtomicBoolean released = new AtomicBoolean();

        private Lease(Entry entry, GenericService service) {
            this.entry = entry;
            this.service = service;
        }

        public GenericService service() { return service; }

        @Override public void close() {
            if (released.compareAndSet(false, true)) { release(entry); }
        }
    }

    private static final class Entry {
        final Key key;
        final CompletableFuture<Reference> creation = new CompletableFuture<>();
        int leases;
        boolean retired;
        Long retiredAtVersion;
        boolean closing;

        Entry(Key key) { this.key = key; }

        Reference publishedReference() {
            if (!creation.isDone() || creation.isCancelled() || creation.isCompletedExceptionally()) {
                return null;
            }
            return creation.getNow(null);
        }
    }

    private final int maximum;
    private final Factory factory;
    private final AutoCloseable model;
    private final Map<Key, Entry> entries = new LinkedHashMap<>(16, .75f, true);
    private final AtomicBoolean closed = new AtomicBoolean();
    private volatile ReferenceRetirementView retirementView;
    private int activeLeases;
    private int closing;

    public DubboReferenceCache(int maximum, Duration connectTimeout) {
        if (maximum < 1) { throw new IllegalArgumentException("maximum references must be positive"); }
        this.maximum = maximum;
        FrameworkModel framework = new FrameworkModel();
        ApplicationModel application = framework.newApplication();
        ApplicationConfig config = new ApplicationConfig("argusgate-dubbo");
        config.setQosEnable(false);
        application.getApplicationConfigManager().setApplication(config);
        this.model = framework::destroy;
        this.factory = key -> create(application, key, connectTimeout);
    }

    DubboReferenceCache(int maximum, Factory factory) {
        this.maximum = maximum;
        this.factory = factory;
        this.model = () -> { };
    }

    /**
     * Leases one Reference. The caller's fixed snapshot version decides whether a retired entry may
     * still serve this attempt; the cache never re-reads the config store or directory here.
     */
    public Lease acquire(Key key, long requestSnapshotVersion) throws InterruptedException {
        while (true) {
            Entry entry;
            Reference evicted = null;
            boolean creator = false;
            synchronized (this) {
                if (closed.get()) { throw unavailable(); }
                entry = entries.get(key);
                if (entry == null) {
                    if (entries.size() + closing >= maximum) {
                        evicted = detachEvictionVictim();
                        if (evicted == null) { throw unavailable(); }
                    } else {
                        entry = new Entry(key);
                        planCreation(entry, key, requestSnapshotVersion);
                        entry.leases++;
                        activeLeases++;
                        entries.put(key, entry);
                        creator = true;
                    }
                } else {
                    if (!admitsLease(entry, requestSnapshotVersion)) { throw unavailable(); }
                    entry.leases++;
                    activeLeases++;
                }
            }
            if (evicted != null) {
                closeDetached(evicted);
                continue;
            }
            if (creator) {
                createInto(entry);
            }
            Reference reference;
            try {
                reference = entry.creation.get();
            } catch (ExecutionException failure) {
                abandon(entry);
                if (failure.getCause() instanceof UpstreamCallException safe) { throw safe; }
                throw safeFailure();
            } catch (CancellationException failure) {
                abandon(entry);
                throw failure;
            } catch (InterruptedException failure) {
                abandon(entry);
                throw failure;
            }
            boolean admitted;
            synchronized (this) {
                admitted = !closed.get() && entries.get(key) == entry
                        && admitsLease(entry, requestSnapshotVersion);
            }
            if (admitted) {
                return new Lease(entry, reference.service());
            }
            abandon(entry);
            throw unavailable();
        }
    }

    /**
     * Called only by the lifecycle worker. Marks retirement, revalidates entries that became valid
     * again, and detaches idle retired entries for an outside-lock physical close.
     */
    void reconcile(ReferenceRetirementView view) {
        Objects.requireNonNull(view);
        List<Reference> retired = new ArrayList<>();
        synchronized (this) {
            if (closed.get()) { return; }
            retirementView = view;
            Iterator<Map.Entry<Key, Entry>> iterator = entries.entrySet().iterator();
            while (iterator.hasNext()) {
                Entry entry = iterator.next().getValue();
                ReferenceRetirementView.Validity validity = view.judge(entry.key);
                if (validity == ReferenceRetirementView.Validity.VALID) {
                    if (!entry.closing) {
                        entry.retired = false;
                        entry.retiredAtVersion = null;
                    }
                    continue;
                }
                entry.retired = true;
                entry.retiredAtVersion = validity == ReferenceRetirementView.Validity.ROUTE_RETIRED
                        ? view.version() : null;
                if (entry.closing || entry.leases > 0 || !entry.creation.isDone()) { continue; }
                Reference reference = entry.publishedReference();
                if (reference == null) { continue; }
                iterator.remove();
                entry.closing = true;
                closing++;
                retired.add(reference);
            }
        }
        for (Reference reference : retired) { closeDetached(reference); }
    }

    /** Caller holds the monitor. Rejections and immediate-retirement plans are decided here. */
    private void planCreation(Entry entry, Key key, long requestSnapshotVersion) {
        ReferenceRetirementView view = retirementView;
        if (view == null) { return; }
        ReferenceRetirementView.Validity validity = view.judge(key);
        if (validity == ReferenceRetirementView.Validity.VALID) { return; }
        if (validity == ReferenceRetirementView.Validity.ROUTE_RETIRED) {
            if (requestSnapshotVersion >= view.version()) { throw unavailable(); }
            entry.retired = true;
            entry.retiredAtVersion = view.version();
            return;
        }
        // The resolved instance is authoritative for this attempt; a new request cannot select a
        // vanished instance because selection runs against the current directory.
        entry.retired = true;
    }

    private static boolean admitsLease(Entry entry, long requestSnapshotVersion) {
        if (!entry.retired) { return true; }
        return entry.retiredAtVersion == null || requestSnapshotVersion < entry.retiredAtVersion;
    }

    private void createInto(Entry entry) {
        Reference reference = null;
        boolean published = false;
        try {
            reference = factory.create(entry.key);
            if (reference == null) { throw new IllegalStateException("reference factory returned no reference"); }
            synchronized (this) {
                if (!closed.get() && entries.get(entry.key) == entry) {
                    entry.creation.complete(reference);
                    published = true;
                } else {
                    entry.creation.completeExceptionally(unavailable());
                    entries.remove(entry.key, entry);
                }
            }
        } catch (Throwable failure) {
            synchronized (this) {
                entries.remove(entry.key, entry);
                entry.creation.completeExceptionally(safeFailure());
            }
        } finally {
            if (!published) { safeClose(reference); }
        }
        if (published) {
            Reference retired = null;
            synchronized (this) { retired = detachIfRetiredIdle(entry); }
            if (retired != null) { closeDetached(retired); }
        }
    }

    private void abandon(Entry entry) {
        release(entry);
    }

    private void release(Entry entry) {
        Reference retired = null;
        synchronized (this) {
            if (activeLeases > 0) { activeLeases--; }
            if (entry.leases > 0) { entry.leases--; }
            retired = detachIfRetiredIdle(entry);
            notifyAll();
        }
        if (retired != null) { closeDetached(retired); }
    }

    /** Caller holds the monitor. Detaches a retired entry whose last lease is gone. */
    private Reference detachIfRetiredIdle(Entry entry) {
        if (!entry.retired || entry.closing || entry.leases > 0) { return null; }
        Reference reference = entry.publishedReference();
        if (reference == null || entries.get(entry.key) != entry) { return null; }
        entries.remove(entry.key, entry);
        entry.closing = true;
        closing++;
        return reference;
    }

    /**
     * Detaches one idle entry under the cache monitor. Physical close happens outside the monitor;
     * closing entries still count against the bound until their close completes.
     */
    private Reference detachEvictionVictim() {
        Iterator<Map.Entry<Key, Entry>> iterator = entries.entrySet().iterator();
        while (iterator.hasNext()) {
            Entry entry = iterator.next().getValue();
            if (entry.closing || entry.leases > 0 || !entry.creation.isDone()) { continue; }
            if (entry.creation.isCancelled() || entry.creation.isCompletedExceptionally()) {
                iterator.remove();
                continue;
            }
            Reference reference = entry.creation.getNow(null);
            if (reference == null) { continue; }
            iterator.remove();
            entry.closing = true;
            closing++;
            return reference;
        }
        return null;
    }

    private void closeDetached(Reference reference) {
        try {
            safeClose(reference);
        } finally {
            synchronized (this) {
                if (closing > 0) { closing--; }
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

    @Override public void close() {
        if (!closed.compareAndSet(false, true)) { return; }
        Thread closer = new Thread(() -> {
            List<Reference> references = new ArrayList<>();
            synchronized (this) {
                long deadline = System.nanoTime() + SHUTDOWN_WAIT_NANOS;
                while (activeLeases > 0 || closing > 0) {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0) { break; }
                    try {
                        TimeUnit.NANOSECONDS.timedWait(this, remaining);
                    } catch (InterruptedException failure) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
                for (Entry entry : entries.values()) {
                    if (!entry.creation.isDone()) {
                        entry.creation.completeExceptionally(unavailable());
                    } else {
                        Reference reference = entry.publishedReference();
                        if (reference != null) { references.add(reference); }
                    }
                    entry.closing = true;
                }
                entries.clear();
            }
            references.forEach(DubboReferenceCache::safeClose);
            try { model.close(); } catch (Exception ignored) { }
        }, "argusgate-dubbo-reference-close");
        closer.setDaemon(true);
        closer.start();
        try {
            // The closer spends up to SHUTDOWN_WAIT_NANOS draining leases before force close.
            closer.join(TimeUnit.NANOSECONDS.toMillis(SHUTDOWN_WAIT_NANOS * 2));
            if (closer.isAlive()) {
                LOG.warn("Dubbo references shutdown timed out");
                closer.interrupt();
            }
        } catch (InterruptedException failure) { Thread.currentThread().interrupt(); }
    }
}
