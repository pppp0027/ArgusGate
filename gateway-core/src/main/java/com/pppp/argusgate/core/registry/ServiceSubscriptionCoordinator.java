package com.pppp.argusgate.core.registry;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.DoubleSupplier;

import com.pppp.argusgate.core.dependency.Dependency;
import com.pppp.argusgate.core.dependency.DependencyStateRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * One control thread owns network work. Queued work is at most one drain plus one retry per active
 * service; callbacks and configuration publication only replace bounded mailboxes.
 */
public final class ServiceSubscriptionCoordinator implements AutoCloseable, DiscoveryReadiness {

    private static final Logger LOG = LoggerFactory.getLogger(ServiceSubscriptionCoordinator.class);
    private static final int EMPTY_CONFIRMATIONS = 2;
    private final Object gate = new Object();
    private final ServiceDirectory directory;
    private final ServiceDiscoveryClient client;
    private final DiscoveryRetryPolicy retryPolicy;
    private final Duration reconcileInterval;
    private final Clock clock;
    private final ScheduledExecutorService scheduler;
    private final DoubleSupplier random;
    private final boolean ownsScheduler;
    private final DependencyStateRegistry dependencies;
    private final Map<String, Subscription> subscriptions = new LinkedHashMap<>();
    private Desired desired = new Desired(Long.MIN_VALUE, Set.of());
    private boolean desiredPending;
    private boolean connectionPending;
    private boolean drainQueued;
    private boolean closed;
    private Boolean connected;
    private ScheduledFuture<?> reconcileTask;
    private long reconcileGeneration;
    private boolean reconcileRunning;
    private volatile Instant lastSuccessfulSync;

    public ServiceSubscriptionCoordinator(ServiceDirectory directory, ServiceDiscoveryClient client,
                                          DiscoveryRetryPolicy retryPolicy, Clock clock,
                                          DependencyStateRegistry dependencies) {
        this(directory, client, retryPolicy, clock, dependencies, Duration.ofSeconds(15));
    }

    public ServiceSubscriptionCoordinator(ServiceDirectory directory, ServiceDiscoveryClient client,
                                          DiscoveryRetryPolicy retryPolicy, Clock clock,
                                          DependencyStateRegistry dependencies, Duration reconcileInterval) {
        this(directory, client, retryPolicy, clock, newScheduler(),
                () -> ThreadLocalRandom.current().nextDouble(), true, dependencies, reconcileInterval);
    }

    public ServiceSubscriptionCoordinator(ServiceDirectory directory, ServiceDiscoveryClient client,
                                          DiscoveryRetryPolicy retryPolicy, Clock clock,
                                          ScheduledExecutorService scheduler, DoubleSupplier random,
                                          DependencyStateRegistry dependencies) {
        this(directory, client, retryPolicy, clock, scheduler, random, false, dependencies,
                Duration.ofSeconds(15));
    }

    public ServiceSubscriptionCoordinator(ServiceDirectory directory, ServiceDiscoveryClient client,
                                          DiscoveryRetryPolicy retryPolicy, Clock clock,
                                          ScheduledExecutorService scheduler, DoubleSupplier random,
                                          DependencyStateRegistry dependencies, Duration reconcileInterval) {
        this(directory, client, retryPolicy, clock, scheduler, random, false, dependencies, reconcileInterval);
    }

    private ServiceSubscriptionCoordinator(ServiceDirectory directory, ServiceDiscoveryClient client,
                                           DiscoveryRetryPolicy retryPolicy, Clock clock,
                                           ScheduledExecutorService scheduler, DoubleSupplier random,
                                           boolean ownsScheduler, DependencyStateRegistry dependencies,
                                           Duration reconcileInterval) {
        this.directory = Objects.requireNonNull(directory);
        this.client = Objects.requireNonNull(client);
        this.retryPolicy = Objects.requireNonNull(retryPolicy);
        this.reconcileInterval = Objects.requireNonNull(reconcileInterval);
        if (reconcileInterval.isZero() || reconcileInterval.isNegative()) {
            throw new IllegalArgumentException("discovery reconcile interval must be positive");
        }
        try {
            reconcileInterval.toNanos();
        } catch (ArithmeticException exception) {
            throw new IllegalArgumentException("discovery reconcile interval is too large");
        }
        this.clock = Objects.requireNonNull(clock);
        this.scheduler = Objects.requireNonNull(scheduler);
        this.random = Objects.requireNonNull(random);
        this.ownsScheduler = ownsScheduler;
        this.dependencies = Objects.requireNonNull(dependencies);
        if (scheduler instanceof ScheduledThreadPoolExecutor executor) {
            executor.setRemoveOnCancelPolicy(true);
        }
    }

    private static ScheduledThreadPoolExecutor newScheduler() {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, task -> {
            Thread thread = new Thread(task, "argusgate-discovery-control");
            thread.setDaemon(true);
            return thread;
        });
        executor.setRemoveOnCancelPolicy(true);
        executor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        return executor;
    }

    public void reconcile(long configVersion, Set<String> services) {
        Set<String> copy = Set.copyOf(services);
        if (copy.stream().anyMatch(service -> !service.matches("[A-Za-z0-9._-]+"))) {
            throw new IllegalArgumentException("discovery service name is invalid");
        }
        synchronized (gate) {
            if (closed || configVersion <= desired.version()) {
                return;
            }
            desired = new Desired(configVersion, copy);
            desiredPending = true;
            enqueueDrain();
        }
    }

    public void checkConnection() {
        synchronized (gate) {
            if (!closed) {
                connectionPending = true;
                enqueueDrain();
            }
        }
    }

    public Instant lastSuccessfulSync() {
        return lastSuccessfulSync;
    }

    /** Last observed discovery connection state; null until the status check runs. */
    public Boolean connected() {
        synchronized (gate) {
            return connected;
        }
    }

    /** True while discovery is disconnected, failing, or waiting for a reconnect sync to confirm. */
    public boolean degraded() {
        synchronized (gate) {
            if (closed) {
                return false;
            }
            if (Boolean.FALSE.equals(connected)) {
                return true;
            }
            for (Subscription subscription : subscriptions.values()) {
                if (subscription.active && (subscription.failure != null || subscription.recoveryPending)) {
                    return true;
                }
            }
            return false;
        }
    }

    @Override
    public boolean initialSyncAttempted() {
        synchronized (gate) {
            if (closed) {
                return false;
            }
            if (desired.services().isEmpty()) {
                return true;
            }
            for (String service : desired.services()) {
                Subscription subscription = subscriptions.get(service);
                if (subscription == null || !subscription.attempted) {
                    return false;
                }
            }
            return true;
        }
    }

    private void enqueueDrain() {
        if (!drainQueued) {
            drainQueued = true;
            try {
                scheduler.execute(this::drain);
            } catch (RejectedExecutionException exception) {
                drainQueued = false;
                if (!closed) {
                    LOG.warn("discovery control unavailable lastSuccessfulSync={}", lastSuccessfulSync);
                }
            }
        }
    }

    private void drain() {
        Desired target;
        boolean inspectConnection;
        synchronized (gate) {
            drainQueued = false;
            if (closed) {
                return;
            }
            target = desiredPending ? desired : null;
            desiredPending = false;
            inspectConnection = connectionPending;
            connectionPending = false;
        }
        if (target != null) {
            applyDesired();
        }
        if (inspectConnection) {
            inspectConnection();
        }
        for (Subscription subscription : activeSubscriptions()) {
            synchronized (gate) {
                Event event = subscription.event;
                subscription.event = null;
                if (event != null && current(subscription) && event.generation() == subscription.generation
                        && event.sequence() == subscription.sequence) {
                    publish(subscription, event.instances(), true);
                }
            }
        }
    }

    private void applyDesired() {
        List<Subscription> removed = new ArrayList<>();
        List<Subscription> added = new ArrayList<>();
        synchronized (gate) {
            if (closed) {
                return;
            }
            subscriptions.values().removeIf(subscription -> {
                if (!desired.services().contains(subscription.service)) {
                    invalidate(subscription);
                    removed.add(subscription);
                    directory.remove(subscription.service);
                    return true;
                }
                return false;
            });
            desired.services().stream().sorted().forEach(service -> {
                if (!subscriptions.containsKey(service)) {
                    Subscription subscription = new Subscription(service);
                    subscriptions.put(service, subscription);
                    added.add(subscription);
                }
            });
            scheduleReconcileIfNeededLocked();
        }
        removed.forEach(this::unsubscribe);
        added.forEach(this::attempt);
    }

    private void inspectConnection() {
        boolean latest;
        try {
            latest = client.connected();
        } catch (RuntimeException exception) {
            latest = false;
        }
        boolean recovered;
        boolean becameConnected;
        synchronized (gate) {
            if (closed) {
                return;
            }
            recovered = Boolean.FALSE.equals(connected) && latest;
            becameConnected = !Boolean.TRUE.equals(connected) && latest;
            if (connected == null || connected != latest) {
                connected = latest;
                LOG.info("discovery connection={} lastSuccessfulSync={}", latest ? "connected" : "disconnected",
                        lastSuccessfulSync);
            }
            if (recovered) {
                for (Subscription subscription : subscriptions.values()) {
                    if (subscription.active) {
                        subscription.recoveryPending = true;
                        subscription.emptyConfirmations = 0;
                        cancelRetry(subscription);
                    }
                }
            }
            if (!latest) {
                cancelReconcileLocked();
            }
        }
        if (recovered) {
            for (Subscription subscription : activeSubscriptions()) {
                attempt(subscription);
            }
        }
        if (becameConnected) {
            synchronized (gate) {
                scheduleReconcileIfNeededLocked();
            }
        }
    }

    private void attempt(Subscription subscription) {
        Consumer<List<UpstreamInstance>> listener;
        boolean subscribe;
        long generation;
        synchronized (gate) {
            if (!current(subscription)) {
                return;
            }
            subscribe = !subscription.subscribed;
            if (subscribe) {
                subscription.generation++;
                subscription.sequence = 0;
                subscription.event = null;
                long attemptGeneration = subscription.generation;
                subscription.listener = instances -> receive(subscription, attemptGeneration, instances);
            }
            listener = subscription.listener;
            generation = subscription.generation;
        }
        if (subscribe) {
            try {
                client.subscribe(subscription.service, listener);
            } catch (RuntimeException exception) {
                synchronized (gate) {
                    if (current(subscription) && generation == subscription.generation) {
                        subscription.generation++;
                        subscription.event = null;
                        subscription.listener = null;
                        failed(subscription, "subscribe");
                    }
                }
                return;
            }
            boolean accepted;
            synchronized (gate) {
                accepted = current(subscription) && generation == subscription.generation;
                if (accepted) {
                    subscription.subscribed = true;
                }
            }
            if (!accepted) {
                // Removal or shutdown won while subscribe was in flight.
                safeUnsubscribe(subscription.service, listener);
                return;
            }
        }
        long sequence;
        boolean pendingEvent;
        synchronized (gate) {
            if (!current(subscription)) {
                return;
            }
            sequence = subscription.sequence;
            pendingEvent = subscription.event != null;
        }
        try {
            List<UpstreamInstance> instances = client.instances(subscription.service);
            synchronized (gate) {
                if (current(subscription) && generation == subscription.generation) {
                    if (!pendingEvent && sequence == subscription.sequence) {
                        applyFetched(subscription, instances);
                    }
                }
            }
        } catch (RuntimeException exception) {
            synchronized (gate) {
                if (current(subscription) && generation == subscription.generation) {
                    failed(subscription, "instances");
                }
            }
        }
    }

    private void receive(Subscription subscription, long generation, List<UpstreamInstance> instances) {
        if (instances == null) {
            return; // A missing response is not an authoritative empty table.
        }
        List<UpstreamInstance> copy = Collections.unmodifiableList(new ArrayList<>(instances));
        synchronized (gate) {
            if (current(subscription) && generation == subscription.generation) {
                subscription.event = new Event(generation, ++subscription.sequence, copy);
                enqueueDrain();
            }
        }
    }

    private void applyFetched(Subscription subscription, List<UpstreamInstance> instances) {
        if (subscription.recoveryPending && instances.isEmpty()) {
            if (!directory.instances(subscription.service).isEmpty()
                    && subscription.emptyConfirmations < EMPTY_CONFIRMATIONS) {
                subscription.emptyConfirmations++;
                subscription.attempted = true;
                if (subscription.emptyConfirmations == 1) {
                    LOG.info("discovery sync=deferred service={} reason=empty-recovery lastSuccessfulSync={}",
                            subscription.service, lastSuccessfulSync);
                }
                scheduleReconcileIfNeededLocked();
                return;
            }
            publish(subscription, instances, false, true);
            return;
        }
        publish(subscription, instances, false);
    }

    private void publish(Subscription subscription, List<UpstreamInstance> instances, boolean authoritativeEvent) {
        publish(subscription, instances, authoritativeEvent, false);
    }

    private void publish(Subscription subscription, List<UpstreamInstance> instances,
                         boolean authoritativeEvent, boolean keepRecoveryPending) {
        boolean hadFailure = subscription.failure != null;
        boolean wasRecoveryPending = subscription.recoveryPending;
        if (!keepRecoveryPending) {
            if (authoritativeEvent || !instances.isEmpty() || !wasRecoveryPending) {
                subscription.recoveryPending = false;
                subscription.emptyConfirmations = 0;
            }
        }
        directory.replace(subscription.service, instances);
        lastSuccessfulSync = clock.instant();
        boolean recovered = !keepRecoveryPending && (hadFailure || wasRecoveryPending);
        subscription.attempted = true;
        if (recovered) {
            LOG.info("discovery sync=recovered service={} instances={} lastSuccessfulSync={}",
                    subscription.service, instances.size(), lastSuccessfulSync);
        }
        subscription.failure = null;
        subscription.failures = 0;
        cancelRetry(subscription);
        if (recovered) {
            dependencies.recordEvent(Dependency.NACOS_DISCOVERY, "sync_recovered", "success");
        }
        scheduleReconcileIfNeededLocked();
    }

    private void failed(Subscription subscription, String operation) {
        subscription.attempted = true;
        if (!operation.equals(subscription.failure)) {
            LOG.warn("discovery sync=failed service={} operation={} lastSuccessfulSync={}",
                    subscription.service, operation, lastSuccessfulSync);
            subscription.failure = operation;
            dependencies.recordEvent(Dependency.NACOS_DISCOVERY,
                    "subscribe".equals(operation) ? "subscribe_failed" : "instances_sync_failed", "failure");
        }
        if (subscription.retry == null && current(subscription)) {
            subscription.failures = Math.min(Integer.MAX_VALUE - 1, subscription.failures) + 1;
            long delay = retryPolicy.delay(subscription.failures, random.getAsDouble()).toNanos();
            subscription.retry = scheduler.schedule(() -> {
                synchronized (gate) {
                    subscription.retry = null;
                    if (!current(subscription)) {
                        return;
                    }
                }
                attempt(subscription);
            }, delay, TimeUnit.NANOSECONDS);
        }
        scheduleReconcileIfNeededLocked();
    }

    private boolean needsReconcileLocked() {
        if (closed || !Boolean.TRUE.equals(connected)) {
            return false;
        }
        for (Subscription subscription : subscriptions.values()) {
            if (subscription.active && (subscription.failure != null || subscription.recoveryPending)) {
                return true;
            }
        }
        return false;
    }

    private void scheduleReconcileIfNeededLocked() {
        if (closed) {
            return;
        }
        if (!needsReconcileLocked()) {
            cancelReconcileLocked();
            return;
        }
        if (reconcileTask != null || reconcileRunning) {
            return;
        }
        long base = reconcileInterval.toNanos();
        double jitter = retryPolicy.jitter();
        long delay = Math.max(1, (long) (base * (1 + jitter * (2 * random.getAsDouble() - 1))));
        long generation = ++reconcileGeneration;
        try {
            reconcileTask = scheduler.schedule(() -> reconcilePass(generation), delay, TimeUnit.NANOSECONDS);
        } catch (RejectedExecutionException exception) {
            reconcileTask = null;
            LOG.warn("discovery control unavailable lastSuccessfulSync={}", lastSuccessfulSync);
        }
    }

    private void cancelReconcileLocked() {
        reconcileGeneration++;
        if (reconcileTask != null) {
            reconcileTask.cancel(false);
            reconcileTask = null;
        }
    }

    private void reconcilePass(long generation) {
        List<Subscription> targets = new ArrayList<>();
        synchronized (gate) {
            if (closed || generation != reconcileGeneration) {
                return;
            }
            reconcileTask = null;
            reconcileRunning = true;
            for (Subscription subscription : subscriptions.values()) {
                if (subscription.active && (subscription.failure != null || subscription.recoveryPending)) {
                    targets.add(subscription);
                }
            }
        }
        try {
            for (Subscription subscription : targets) {
                synchronized (gate) {
                    if (!current(subscription)
                            || (subscription.failure == null && !subscription.recoveryPending)) {
                        continue;
                    }
                }
                attempt(subscription);
            }
        } finally {
            synchronized (gate) {
                reconcileRunning = false;
                scheduleReconcileIfNeededLocked();
            }
        }
    }

    private boolean current(Subscription subscription) {
        return !closed && subscription.active && desired.services().contains(subscription.service)
                && subscriptions.get(subscription.service) == subscription;
    }

    private List<Subscription> activeSubscriptions() {
        synchronized (gate) {
            return List.copyOf(subscriptions.values());
        }
    }

    private void cancelRetry(Subscription subscription) {
        if (subscription.retry != null) {
            subscription.retry.cancel(false);
            subscription.retry = null;
        }
    }

    private void invalidate(Subscription subscription) {
        subscription.active = false;
        subscription.generation++;
        subscription.event = null;
        cancelRetry(subscription);
    }

    private void unsubscribe(Subscription subscription) {
        if (subscription.subscribed && subscription.listener != null) {
            safeUnsubscribe(subscription.service, subscription.listener);
        }
    }

    private void safeUnsubscribe(String service, Consumer<List<UpstreamInstance>> listener) {
        try {
            client.unsubscribe(service, listener);
        } catch (RuntimeException exception) {
            LOG.warn("discovery unsubscribe failed service={} lastSuccessfulSync={}", service, lastSuccessfulSync);
        }
    }

    @Override
    public void close() {
        List<Subscription> removed;
        synchronized (gate) {
            if (closed) {
                return;
            }
            closed = true;
            cancelReconcileLocked();
            removed = List.copyOf(subscriptions.values());
            removed.forEach(this::invalidate);
            subscriptions.clear();
            desired = new Desired(desired.version(), Set.of());
            desiredPending = false;
            connectionPending = false;
        }
        Runnable cleanup = () -> {
            removed.forEach(this::unsubscribe);
            try {
                client.close();
            } catch (RuntimeException exception) {
                LOG.warn("discovery close failed lastSuccessfulSync={}", lastSuccessfulSync);
            }
        };
        if (ownsScheduler) {
            try {
                Future<?> completion = scheduler.submit(cleanup);
                completion.get(2, TimeUnit.SECONDS);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            } catch (Exception exception) {
                LOG.warn("discovery close incomplete lastSuccessfulSync={}", lastSuccessfulSync);
            } finally {
                scheduler.shutdownNow();
            }
        } else {
            // The injected scheduler need not have a running thread (deterministic tests).
            try {
                cleanup.run();
            } finally {
                scheduler.shutdownNow();
            }
        }
    }

    private record Desired(long version, Set<String> services) { }
    private record Event(long generation, long sequence, List<UpstreamInstance> instances) { }

    private static final class Subscription {
        private final String service;
        private boolean active = true;
        private boolean subscribed;
        private boolean attempted;
        private long generation;
        private long sequence;
        private int failures;
        private String failure;
        private boolean recoveryPending;
        private int emptyConfirmations;
        private Consumer<List<UpstreamInstance>> listener;
        private Event event;
        private ScheduledFuture<?> retry;

        private Subscription(String service) {
            this.service = service;
        }
    }
}
