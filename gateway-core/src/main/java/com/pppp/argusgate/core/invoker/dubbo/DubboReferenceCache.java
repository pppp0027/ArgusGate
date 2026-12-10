package com.pppp.argusgate.core.invoker.dubbo;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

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

/** Owns single-flight, bounded direct References and rejects retired targets at creation publication. */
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

    private final int maximum;
    private final Factory factory;
    private final AutoCloseable model;
    private final Map<Key, CompletableFuture<Reference>> entries = new LinkedHashMap<>(16, .75f, true);
    private Predicate<Key> allowed = key -> true;
    private final java.util.concurrent.atomic.AtomicBoolean closed = new java.util.concurrent.atomic.AtomicBoolean();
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

    synchronized void admission(Predicate<Key> allowed) {
        this.allowed = Objects.requireNonNull(allowed);
    }

    public GenericService get(Key key) throws InterruptedException {
        while (true) {
            CompletableFuture<Reference> slot;
            boolean creator = false;
            Reference evicted = null;
            synchronized (this) {
                checkAllowed(key);
                slot = entries.get(key);
                if (slot == null) {
                    if (entries.size() + closing >= maximum) {
                        evicted = detachEvictionVictim();
                    }
                    if (evicted == null) {
                        slot = new CompletableFuture<>();
                        entries.put(key, slot);
                        creator = true;
                    }
                }
            }
            if (evicted != null) {
                closeDetached(evicted);
                continue;
            }
            if (creator) {
                Reference reference = null;
                boolean discard = false;
                try {
                    reference = factory.create(key);
                    synchronized (this) {
                        if (closed.get() || !allowed.test(key) || entries.get(key) != slot) {
                            entries.remove(key, slot);
                            slot.completeExceptionally(DubboCallExecutor.unavailable());
                            discard = true;
                        } else {
                            slot.complete(reference);
                        }
                    }
                } catch (Throwable failure) {
                    if (reference != null) { safeClose(reference); }
                    synchronized (this) {
                        entries.remove(key, slot);
                        slot.completeExceptionally(safeFailure());
                    }
                }
                if (discard) { safeClose(reference); }
            }
            try {
                Reference reference = slot.get();
                synchronized (this) { checkAllowed(key); }
                return reference.service();
            } catch (ExecutionException failure) {
                if (failure.getCause() instanceof UpstreamCallException safe) { throw safe; }
                throw safeFailure();
            }
        }
    }

    /** Called only by the lifecycle worker, never by a publication/discovery callback. */
    public void retireInvalid() {
        if (closed.get()) { return; }
        List<Reference> retired = new ArrayList<>();
        synchronized (this) {
            Iterator<Map.Entry<Key, CompletableFuture<Reference>>> iterator = entries.entrySet().iterator();
            while (iterator.hasNext()) {
                var entry = iterator.next();
                if (!allowed.test(entry.getKey())) {
                    CompletableFuture<Reference> slot = entry.getValue();
                    iterator.remove();
                    if (!slot.isDone()) {
                        slot.completeExceptionally(DubboCallExecutor.unavailable());
                    } else if (!slot.isCompletedExceptionally()) {
                        Reference reference = slot.getNow(null);
                        if (reference != null) {
                            retired.add(reference);
                            closing++;
                        }
                    }
                }
            }
        }
        for (Reference reference : retired) { closeDetached(reference); }
    }

    private void checkAllowed(Key key) {
        if (closed.get() || !allowed.test(key)) { throw DubboCallExecutor.unavailable(); }
    }

    /**
     * Detaches one completed entry under the cache monitor. Physical close happens outside the
     * monitor; closing entries still count against the bound until their close completes.
     */
    private Reference detachEvictionVictim() {
        Iterator<Map.Entry<Key, CompletableFuture<Reference>>> iterator = entries.entrySet().iterator();
        while (iterator.hasNext()) {
            var entry = iterator.next();
            CompletableFuture<Reference> slot = entry.getValue();
            if (!slot.isDone()) { continue; }
            iterator.remove();
            if (slot.isCompletedExceptionally()) { return null; }
            Reference reference = slot.getNow(null);
            if (reference == null) { return null; }
            closing++;
            return reference;
        }
        throw DubboCallExecutor.unavailable();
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
        try { reference.close(); } catch (RuntimeException ignored) { }
    }

    private static UpstreamCallException safeFailure() {
        return new UpstreamCallException(GatewayErrorCode.BAD_GATEWAY, false, false, AttemptFailureKind.CONNECT_FAILURE);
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
                for (CompletableFuture<Reference> slot : entries.values()) {
                    if (!slot.isDone()) {
                        slot.completeExceptionally(DubboCallExecutor.unavailable());
                    } else if (!slot.isCompletedExceptionally()) {
                        Reference reference = slot.getNow(null);
                        if (reference != null) { references.add(reference); }
                    }
                }
                entries.clear();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (closing > 0) {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0) { break; }
                    try {
                        TimeUnit.NANOSECONDS.timedWait(this, remaining);
                    } catch (InterruptedException failure) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
            references.forEach(DubboReferenceCache::safeClose);
            try { model.close(); } catch (Exception ignored) { }
        }, "argusgate-dubbo-reference-close");
        closer.setDaemon(true);
        closer.start();
        try {
            closer.join(2000);
            if (closer.isAlive()) {
                org.slf4j.LoggerFactory.getLogger(DubboReferenceCache.class).warn("Dubbo references shutdown timed out");
                closer.interrupt();
            }
        } catch (InterruptedException failure) { Thread.currentThread().interrupt(); }
    }
}
