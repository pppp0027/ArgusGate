package com.pppp.argusgate.core.registry;

import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import com.pppp.argusgate.core.observability.ObservationHandle;

/** Owns narrow directory invalidation subscriptions; consumers re-read authoritative state. */
final class DirectoryChangeSubscriptions {
    private final CopyOnWriteArrayList<Registration> registrations = new CopyOnWriteArrayList<>();

    ObservationHandle add(Runnable listener) {
        Registration registration = new Registration(Objects.requireNonNull(listener));
        registrations.add(registration);
        return () -> {
            registration.closed.set(true);
            registrations.remove(registration);
        };
    }

    void changed() { registrations.forEach(Registration::notifyChange); }

    static void notifyInitial(Runnable listener) {
        try { listener.run(); } catch (RuntimeException ignored) { /* Subscriber failure is isolated. */ }
    }

    private record Registration(Runnable listener, AtomicBoolean closed) {
        Registration(Runnable listener) { this(listener, new AtomicBoolean()); }
        void notifyChange() {
            if (!closed.get()) { notifyInitial(listener); }
        }
    }
}
