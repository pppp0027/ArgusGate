package com.pppp.argusgate.core.observability.micrometer;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import com.pppp.argusgate.core.config.GatewayConfigStore;
import com.pppp.argusgate.core.dependency.DependencyStateRegistry;
import com.pppp.argusgate.core.observability.ObservationHandle;
import com.pppp.argusgate.core.registry.ServiceDirectory;
import com.pppp.argusgate.core.resilience.CircuitBreakerRegistry;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * State-derived metrics: circuit/service/config/dependency gauges and event adaptation.
 * Observer registration, initial-snapshot application, rollback on construction failure and
 * idempotent shutdown live here so lifecycle handling is not repeated in individual callbacks.
 */
final class StateMetrics implements AutoCloseable {

    private final AtomicBoolean closed = new AtomicBoolean();
    private final List<ObservationHandle> registrations;

    StateMetrics(MeterRegistry registry, GatewayConfigStore configStore, ServiceDirectory directory,
                 CircuitBreakerRegistry circuits, DependencyStateRegistry dependencies) {
        BooleanSupplier stopped = closed::get;
        CircuitMetrics circuitMetrics = new CircuitMetrics(registry, stopped);
        ServiceMetrics serviceMetrics = new ServiceMetrics(registry, directory, stopped);
        ConfigMetrics configMetrics = new ConfigMetrics(registry, configStore, stopped);
        DependencyMetrics dependencyMetrics = new DependencyMetrics(registry, dependencies, stopped);

        List<ObservationHandle> handles = new ArrayList<>();
        try {
            CircuitBreakerRegistry.Observation circuitObservation = circuits.observe(circuitMetrics);
            handles.add(circuitObservation);
            for (CircuitBreakerRegistry.StateView view : circuitObservation.initialStates()) {
                circuitMetrics.applyInitial(view);
            }

            ServiceDirectory.Observation directoryObservation = directory.observe(serviceMetrics);
            handles.add(directoryObservation);
            for (ServiceDirectory.ServiceView view : directoryObservation.initialServices()) {
                serviceMetrics.applyInitial(view);
            }
            handles.add(configStore.onPublish(
                    snapshot -> serviceMetrics.configuredServicesChanged(snapshot.referencedServices())));

            handles.add(configStore.onUpdate(configMetrics));
            handles.add(dependencies.onEvent(dependencyMetrics));
        } catch (RuntimeException | Error failure) {
            closed.set(true);
            for (ObservationHandle handle : handles) {
                try {
                    handle.close();
                } catch (RuntimeException ignored) {
                    // Rollback is best-effort; the construction failure remains the primary error.
                }
            }
            throw failure;
        }
        registrations = List.copyOf(handles);
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        for (ObservationHandle registration : registrations) {
            try {
                registration.close();
            } catch (RuntimeException ignored) {
                // Shutdown is idempotent and must not fail the Spring context.
            }
        }
    }
}
