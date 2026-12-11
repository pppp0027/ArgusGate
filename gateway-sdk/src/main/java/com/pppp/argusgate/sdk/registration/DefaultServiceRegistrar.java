package com.pppp.argusgate.sdk.registration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/** Owns the single registration attempt and exclusive cleanup ownership; no Spring or Nacos APIs. */
public final class DefaultServiceRegistrar implements ServiceRegistrar {
    private static final Logger log = LoggerFactory.getLogger(DefaultServiceRegistrar.class);
    private static final String STARTUP_FAILURE = "ArgusGate SDK registration failed; cleanup attempted";

    public enum State { NEW, REGISTERING, REGISTERED, PARTIAL, CLOSING, CLOSED }

    private final Object lock = new Object();
    private final RegistrationClientFactory factory;
    private final boolean failFast;
    private final CompletableFuture<Void> closed = new CompletableFuture<>();
    private final Deque<List<ServiceEndpoint>> registered = new ArrayDeque<>();
    private State state = State.NEW;
    // The registration thread retains ownership across external calls, including failed-batch cleanup.
    private boolean executing;
    private RegistrationClient client;

    public DefaultServiceRegistrar(RegistrationClientFactory factory, boolean failFast) {
        this.factory = factory;
        this.failFast = failFast;
    }

    public State state() {
        synchronized (lock) {
            return state;
        }
    }

    @Override
    public void register(List<ServiceEndpoint> endpoints) {
        List<List<ServiceEndpoint>> batches = batches(endpoints);
        synchronized (lock) {
            if (state != State.NEW) {
                return;
            }
            state = State.REGISTERING;
            executing = true;
        }
        boolean failed = false;
        boolean fatal = false;
        try {
            try {
                RegistrationClient created = factory.create();
                if (created == null) {
                    throw new IllegalStateException();
                }
                synchronized (lock) {
                    client = created;
                }
            } catch (Exception ignored) {
                failed = true;
                fatal = failFast;
                log.warn("ArgusGate SDK client creation failed");
            }
            if (client != null) {
                for (List<ServiceEndpoint> batch : batches) {
                    synchronized (lock) {
                        if (state == State.CLOSING) {
                            break;
                        }
                        // Claim this external operation before releasing the lock.
                    }
                    try {
                        client.register(batch);
                        synchronized (lock) {
                            registered.addLast(batch);
                        }
                        batch.forEach(endpoint -> log.info(
                                "ArgusGate SDK registered service={} protocol={} group={} ip={} port={} weight={}",
                                endpoint.service(), endpoint.protocol(), endpoint.group(), endpoint.ip(),
                                endpoint.port(), endpoint.weight()));
                    } catch (Exception ignored) {
                        failed = true;
                        batch.forEach(endpoint -> log.warn(
                                "ArgusGate SDK registration failed service={} protocol={} port={}",
                                endpoint.service(), endpoint.protocol(), endpoint.port()));
                        // A failed request may already have been accepted remotely. Keep exclusive ownership.
                        deregister(batch);
                        if (failFast) {
                            fatal = true;
                            break;
                        }
                    }
                }
            }
        } finally {
            boolean cleanup;
            synchronized (lock) {
                cleanup = fatal || state == State.CLOSING || registered.isEmpty();
                if (cleanup) {
                    state = State.CLOSING;
                } else {
                    state = failed ? State.PARTIAL : State.REGISTERED;
                    executing = false;
                }
            }
            if (cleanup) {
                finishClose();
            }
        }
        if (fatal) {
            throw new IllegalStateException(STARTUP_FAILURE);
        }
    }

    @Override
    public CompletionStage<Void> closeAsync() {
        boolean cleanup = false;
        synchronized (lock) {
            if (state != State.CLOSED) {
                state = State.CLOSING;
                if (!executing) {
                    executing = true;
                    cleanup = true;
                }
            }
        }
        if (cleanup) {
            finishClose();
        }
        // Do not expose the writable completion to callers.
        return closed.minimalCompletionStage();
    }

    private void finishClose() {
        List<List<ServiceEndpoint>> cleanup = new ArrayList<>();
        RegistrationClient closingClient;
        synchronized (lock) {
            while (!registered.isEmpty()) {
                cleanup.add(registered.removeLast());
            }
            closingClient = client;
        }
        for (List<ServiceEndpoint> batch : cleanup) {
            deregister(batch);
        }
        if (closingClient != null) {
            try {
                closingClient.close();
                log.info("ArgusGate SDK client closed");
            } catch (Exception ignored) {
                log.warn("ArgusGate SDK client close failed");
            }
        }
        synchronized (lock) {
            client = null;
            executing = false;
            state = State.CLOSED;
        }
        closed.complete(null);
    }

    private void deregister(List<ServiceEndpoint> batch) {
        try {
            client.deregister(batch);
        } catch (Exception ignored) {
            log.warn("ArgusGate SDK deregistration failed");
        }
    }

    private static List<List<ServiceEndpoint>> batches(List<ServiceEndpoint> endpoints) {
        record Key(String service, String group) { }
        Map<Key, List<ServiceEndpoint>> grouped = new TreeMap<>(
                Comparator.comparing(Key::service).thenComparing(Key::group));
        for (ServiceEndpoint endpoint : List.copyOf(endpoints)) {
            grouped.computeIfAbsent(new Key(endpoint.service(), endpoint.group()), key -> new ArrayList<>())
                    .add(endpoint);
        }
        return grouped.values().stream().map(batch -> batch.stream()
                .sorted(Comparator.comparing(ServiceEndpoint::protocol).thenComparingInt(ServiceEndpoint::port))
                .toList()).toList();
    }
}
