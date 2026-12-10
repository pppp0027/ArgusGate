package com.pppp.argusgate.core.invoker.dubbo;

import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import com.pppp.argusgate.core.config.GatewayConfigStore;
import com.pppp.argusgate.core.observability.ObservationHandle;
import com.pppp.argusgate.core.registry.ServiceDirectory;
import com.pppp.argusgate.model.route.UpstreamTarget;

/** Reconciles reference retirement off publication threads; admission always reads current owners. */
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
        cache.admission(this::allowed);
        publication = store.onPublish(snapshot -> wakeup());
        instances = directory.onInstancesChanged(this::wakeup);
    }

    private boolean allowed(DubboReferenceCache.Key key) {
        if (closed.get()) { return false; }
        boolean routePresent = store.current().routes().routes().stream().anyMatch(route ->
                route.target() instanceof UpstreamTarget.Dubbo target
                && target.serviceName().equals(key.service()) && target.interfaceName().equals(key.interfaceName())
                && target.group().equals(key.group()) && target.version().equals(key.version()));
        return routePresent && directory.instances(key.service()).stream().anyMatch(instance ->
                "dubbo".equals(instance.scheme()) && instance.host().equals(key.host()) && instance.port() == key.port());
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
            while (!closed.get() && dirty.getAndSet(false)) { cache.retireInvalid(); }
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
