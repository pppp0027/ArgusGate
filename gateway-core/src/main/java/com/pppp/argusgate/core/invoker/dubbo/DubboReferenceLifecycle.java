package com.pppp.argusgate.core.invoker.dubbo;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import com.pppp.argusgate.core.config.GatewayConfigSnapshot;
import com.pppp.argusgate.core.config.GatewayConfigStore;
import com.pppp.argusgate.core.observability.ObservationHandle;
import com.pppp.argusgate.core.registry.ServiceDirectory;
import com.pppp.argusgate.model.route.Route;
import com.pppp.argusgate.model.route.UpstreamTarget;

/**
 * Derives an immutable validity view off publication threads and hands it to the cache retirement
 * pass. It never runs on the request path and never closes References on a publication or
 * discovery callback thread.
 */
public final class DubboReferenceLifecycle implements AutoCloseable {
    private final GatewayConfigStore store;
    private final ServiceDirectory directory;
    private final DubboReferenceCache cache;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean dirty = new AtomicBoolean();
    private final AtomicBoolean scheduled = new AtomicBoolean();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(action -> {
        Thread thread = new Thread(action, "argusgate-dubbo-retirement");
        thread.setDaemon(true);
        return thread;
    });
    private final ObservationHandle publication;
    private final ObservationHandle instances;

    public DubboReferenceLifecycle(GatewayConfigStore store, ServiceDirectory directory, DubboReferenceCache cache) {
        this.store = store;
        this.directory = directory;
        this.cache = cache;
        publication = store.onPublish(snapshot -> wakeup());
        instances = directory.onInstancesChanged(this::wakeup);
    }

    /** Visible for deterministic view tests; the request path must never call this. */
    ReferenceRetirementView retirementView() {
        GatewayConfigSnapshot snapshot = store.current();
        Map<String, Set<ReferenceRetirementView.RouteIdentity>> routes = new HashMap<>();
        Map<String, Set<ReferenceRetirementView.InstanceAddress>> instances = new HashMap<>();
        for (Route route : snapshot.routes().routes()) {
            if (!(route.target() instanceof UpstreamTarget.Dubbo target)) { continue; }
            routes.computeIfAbsent(target.serviceName(), service -> new HashSet<>())
                    .add(new ReferenceRetirementView.RouteIdentity(
                            target.interfaceName(), target.group(), target.version()));
            Set<ReferenceRetirementView.InstanceAddress> addresses = new HashSet<>();
            for (var instance : directory.instances(target.serviceName())) {
                if ("dubbo".equals(instance.scheme())) {
                    addresses.add(new ReferenceRetirementView.InstanceAddress(instance.host(), instance.port()));
                }
            }
            instances.put(target.serviceName(), addresses);
        }
        return new ReferenceRetirementView(snapshot.version(), routes, instances);
    }

    private void wakeup() {
        if (closed.get()) { return; }
        dirty.set(true);
        if (!scheduled.compareAndSet(false, true)) { return; }
        try { worker.execute(this::reconcile); }
        catch (RejectedExecutionException ignored) { scheduled.set(false); }
    }

    private void reconcile() {
        try {
            while (!closed.get() && dirty.getAndSet(false)) { cache.reconcile(retirementView()); }
        } finally {
            scheduled.set(false);
            if (dirty.get() && !closed.get()) { wakeup(); }
        }
    }

    @Override public void close() {
        if (!closed.compareAndSet(false, true)) { return; }
        publication.close();
        instances.close();
        worker.shutdownNow();
        try { worker.awaitTermination(2, TimeUnit.SECONDS); }
        catch (InterruptedException failure) { Thread.currentThread().interrupt(); }
    }
}
