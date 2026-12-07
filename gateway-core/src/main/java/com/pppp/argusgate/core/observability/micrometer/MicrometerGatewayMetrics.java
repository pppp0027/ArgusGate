package com.pppp.argusgate.core.observability.micrometer;

import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import com.pppp.argusgate.core.config.GatewayConfigStore;
import com.pppp.argusgate.core.dependency.Dependency;
import com.pppp.argusgate.core.dependency.DependencyState;
import com.pppp.argusgate.core.dependency.DependencyStateRegistry;
import com.pppp.argusgate.core.observability.GatewayMetrics;
import com.pppp.argusgate.core.observability.MetricLabels;
import com.pppp.argusgate.core.observability.MetricsContract.Label;
import com.pppp.argusgate.core.registry.InstanceHealthEvent;
import com.pppp.argusgate.core.registry.ServiceDirectory;
import com.pppp.argusgate.core.resilience.CircuitBreakerRegistry;
import com.pppp.argusgate.core.resilience.CircuitState;
import com.pppp.argusgate.model.route.Route;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

import static com.pppp.argusgate.core.observability.MetricsContract.CIRCUIT_REJECTIONS;
import static com.pppp.argusgate.core.observability.MetricsContract.CIRCUIT_STATE;
import static com.pppp.argusgate.core.observability.MetricsContract.CIRCUIT_TRANSITIONS;
import static com.pppp.argusgate.core.observability.MetricsContract.CONFIG_API_KEYS;
import static com.pppp.argusgate.core.observability.MetricsContract.CONFIG_LAST_SUCCESS_TIMESTAMP;
import static com.pppp.argusgate.core.observability.MetricsContract.CONFIG_ROUTES;
import static com.pppp.argusgate.core.observability.MetricsContract.CONFIG_UPDATES;
import static com.pppp.argusgate.core.observability.MetricsContract.CONFIG_VERSION;
import static com.pppp.argusgate.core.observability.MetricsContract.DEPENDENCY_EVENTS;
import static com.pppp.argusgate.core.observability.MetricsContract.DEPENDENCY_STATE;
import static com.pppp.argusgate.core.observability.MetricsContract.HTTP_REQUEST_DURATION;
import static com.pppp.argusgate.core.observability.MetricsContract.HTTP_REQUESTS;
import static com.pppp.argusgate.core.observability.MetricsContract.HTTP_RETRIES;
import static com.pppp.argusgate.core.observability.MetricsContract.HTTP_UPSTREAM_ATTEMPTS;
import static com.pppp.argusgate.core.observability.MetricsContract.HTTP_UPSTREAM_DURATION;
import static com.pppp.argusgate.core.observability.MetricsContract.INSTANCE_HEALTH_EVENTS;
import static com.pppp.argusgate.core.observability.MetricsContract.RATE_LIMIT_DECISIONS;
import static com.pppp.argusgate.core.observability.MetricsContract.SERVICE_INSTANCES;

/**
 * Micrometer adapter for the neutral telemetry boundary. All recording is exception-isolated so a
 * broken registry cannot alter a gateway response or circuit/discovery state.
 */
public final class MicrometerGatewayMetrics implements GatewayMetrics, AutoCloseable {

    private final MeterRegistry registry;
    private final GatewayConfigStore configStore;
    private final ServiceDirectory directory;
    private final CircuitBreakerRegistry circuits;
    private final DependencyStateRegistry dependencies;
    private final Map<String, CircuitMeters> circuitMeters = new ConcurrentHashMap<>();
    private final Map<String, ServiceMeters> serviceMeters = new ConcurrentHashMap<>();
    private final Runnable configRegistration;
    private final Runnable dependencyRegistration;
    private final Runnable circuitRegistration;
    private final Runnable directoryRegistration;

    public MicrometerGatewayMetrics(MeterRegistry registry, GatewayConfigStore configStore,
                                    ServiceDirectory directory, CircuitBreakerRegistry circuits,
                                    DependencyStateRegistry dependencies) {
        this.registry = registry;
        this.configStore = configStore;
        this.directory = directory;
        this.circuits = circuits;
        this.dependencies = dependencies;
        registerConfigGauges();
        registerDependencyGauges();
        for (Route route : configStore.current().routes().routes()) {
            if (route.resiliencePolicy() != null && route.resiliencePolicy().circuitBreaker() != null) {
                circuits.state(route.routeId()).ifPresent(state -> circuitState(route.routeId(), state));
            }
        }
        for (String service : configStore.current().referencedServices()) {
            registerServiceMeters(service);
        }
        circuitRegistration = circuits.observer(new CircuitBreakerRegistry.Observer() {
            @Override
            public void registered(String routeId, CircuitState state) {
                circuitState(routeId, state);
            }

            @Override
            public void transitioned(String routeId, CircuitState from, CircuitState to, String reason) {
                circuitTransition(routeId, from.logValue(), to.logValue(), reason);
                circuitState(routeId, to);
            }

            @Override
            public void rejected(String routeId, CircuitState state) {
                circuitRejection(routeId, state.logValue());
            }

            @Override
            public void removed(String routeId) {
                removeCircuitMeters(routeId);
            }
        });
        directoryRegistration = directory.observer(new ServiceDirectory.Observer() {
            @Override
            public void instancesReplaced(String service) {
                registerServiceMeters(service);
            }

            @Override
            public void serviceRemoved(String service) {
                removeServiceMeters(service);
            }

            @Override
            public void healthEvent(InstanceHealthEvent event) {
                instanceHealth(event.key().serviceName(),
                        event.kind() == InstanceHealthEvent.Kind.EJECTED ? "ejected" : "recovered",
                        event.reason());
            }
        });
        configRegistration = configStore.onUpdate((source, success) ->
                configUpdate(source, success ? "success" : "failure"));
        dependencyRegistration = dependencies.onEvent(event -> dependencyEvent(
                event.dependency().label(), event.event(), event.result()));
    }

    @Override
    public void request(String route, String method, String status, String errorCode,
                        String outcome, long durationNanos) {
        try {
            String routeLabel = MetricLabels.route(route);
            String methodLabel = MetricLabels.method(method);
            registry.counter(HTTP_REQUESTS,
                    Label.ROUTE, routeLabel, Label.METHOD, methodLabel, Label.STATUS, status,
                    Label.ERROR_CODE, errorCode, Label.OUTCOME, outcome).increment();
            Timer.builder(HTTP_REQUEST_DURATION)
                    .tags(Label.ROUTE, routeLabel, Label.METHOD, methodLabel, Label.STATUS, status,
                            Label.OUTCOME, outcome)
                    .register(registry)
                    .record(durationNanos, TimeUnit.NANOSECONDS);
        } catch (RuntimeException ignored) {
            // Telemetry is best-effort; the response has already been decided.
        }
    }

    @Override
    public void upstreamAttempt(String route, String result, long durationNanos) {
        try {
            String routeLabel = MetricLabels.route(route);
            registry.counter(HTTP_UPSTREAM_ATTEMPTS, Label.ROUTE, routeLabel, Label.RESULT, result)
                    .increment();
            Timer.builder(HTTP_UPSTREAM_DURATION).tags(Label.ROUTE, routeLabel, Label.RESULT, result)
                    .register(registry)
                    .record(durationNanos, TimeUnit.NANOSECONDS);
        } catch (RuntimeException ignored) {
            // Best-effort telemetry.
        }
    }

    @Override
    public void retry(String route, String reason) {
        try {
            registry.counter(HTTP_RETRIES, Label.ROUTE, MetricLabels.route(route), Label.REASON, reason)
                    .increment();
        } catch (RuntimeException ignored) {
            // Best-effort telemetry.
        }
    }

    @Override
    public void rateLimit(String route, String dimension, String outcome) {
        try {
            registry.counter(RATE_LIMIT_DECISIONS, Label.ROUTE, MetricLabels.route(route),
                    Label.DIMENSION, dimension.toLowerCase(Locale.ROOT), Label.OUTCOME, outcome).increment();
        } catch (RuntimeException ignored) {
            // Best-effort telemetry.
        }
    }

    @Override
    public void circuitTransition(String route, String fromState, String toState, String reason) {
        try {
            registry.counter(CIRCUIT_TRANSITIONS, Label.ROUTE, MetricLabels.route(route),
                    Label.FROM_STATE, fromState, Label.TO_STATE, toState, Label.REASON, reason).increment();
        } catch (RuntimeException ignored) {
            // Best-effort telemetry.
        }
    }

    @Override
    public void circuitRejection(String route, String state) {
        try {
            registry.counter(CIRCUIT_REJECTIONS, Label.ROUTE, MetricLabels.route(route),
                    Label.STATE, state).increment();
        } catch (RuntimeException ignored) {
            // Best-effort telemetry.
        }
    }

    @Override
    public void instanceHealth(String service, String event, String reason) {
        try {
            registry.counter(INSTANCE_HEALTH_EVENTS, Label.SERVICE, MetricLabels.service(service),
                    Label.EVENT, event, Label.REASON, reason).increment();
        } catch (RuntimeException ignored) {
            // Best-effort telemetry.
        }
    }

    @Override
    public void configUpdate(String source, String result) {
        try {
            registry.counter(CONFIG_UPDATES, Label.SOURCE, source.toLowerCase(Locale.ROOT),
                    Label.RESULT, result).increment();
        } catch (RuntimeException ignored) {
            // Best-effort telemetry.
        }
    }

    @Override
    public void dependencyEvent(String dependency, String event, String result) {
        try {
            registry.counter(DEPENDENCY_EVENTS, Label.DEPENDENCY, dependency,
                    Label.EVENT, event, Label.RESULT, result).increment();
        } catch (RuntimeException ignored) {
            // Best-effort telemetry.
        }
    }

    private void registerConfigGauges() {
        String source = configStore.current().origin().source().toLowerCase(Locale.ROOT);
        Gauge.builder(CONFIG_VERSION, configStore, store -> store.current().version())
                .tags(Label.SOURCE, source).register(registry);
        Gauge.builder(CONFIG_ROUTES, configStore, store -> store.current().routeCount())
                .register(registry);
        Gauge.builder(CONFIG_API_KEYS, configStore, store -> store.current().keyCount())
                .register(registry);
        Gauge.builder(CONFIG_LAST_SUCCESS_TIMESTAMP, configStore,
                        store -> store.current().loadedAt().toEpochMilli() / 1000.0)
                .tags(Label.SOURCE, source).register(registry);
    }

    private void registerDependencyGauges() {
        for (Dependency dependency : Dependency.values()) {
            for (DependencyState state : DependencyState.values()) {
                Gauge.builder(DEPENDENCY_STATE, dependencies,
                                value -> value.status(dependency).state() == state ? 1.0 : 0.0)
                        .tags(Label.DEPENDENCY, dependency.label(), Label.STATE, state.label())
                        .register(registry);
            }
        }
    }

    private void circuitState(String routeId, CircuitState state) {
        if (state == CircuitState.DISABLED) {
            return;
        }
        CircuitMeters meters = circuitMeters.computeIfAbsent(routeId, this::createCircuitMeters);
        meters.current().set(state);
    }

    private CircuitMeters createCircuitMeters(String routeId) {
        String routeLabel = MetricLabels.route(routeId);
        AtomicReference<CircuitState> current = new AtomicReference<>(CircuitState.CLOSED);
        Gauge closed = Gauge.builder(CIRCUIT_STATE, current,
                        value -> value.get() == CircuitState.CLOSED ? 1.0 : 0.0)
                .tags(Label.ROUTE, routeLabel, Label.STATE, CircuitState.CLOSED.logValue()).register(registry);
        Gauge open = Gauge.builder(CIRCUIT_STATE, current,
                        value -> value.get() == CircuitState.OPEN ? 1.0 : 0.0)
                .tags(Label.ROUTE, routeLabel, Label.STATE, CircuitState.OPEN.logValue()).register(registry);
        Gauge halfOpen = Gauge.builder(CIRCUIT_STATE, current,
                        value -> value.get() == CircuitState.HALF_OPEN ? 1.0 : 0.0)
                .tags(Label.ROUTE, routeLabel, Label.STATE, CircuitState.HALF_OPEN.logValue()).register(registry);
        return new CircuitMeters(current, closed, open, halfOpen);
    }

    private void removeCircuitMeters(String routeId) {
        CircuitMeters meters = circuitMeters.remove(routeId);
        if (meters != null) {
            remove(meters.closed());
            remove(meters.open());
            remove(meters.halfOpen());
        }
    }

    private void registerServiceMeters(String service) {
        serviceMeters.computeIfAbsent(service, value -> {
            String serviceLabel = MetricLabels.service(value);
            Gauge available = Gauge.builder(SERVICE_INSTANCES, directory,
                            current -> current.instanceCount(value, ServiceDirectory.InstanceState.AVAILABLE))
                    .tags(Label.SERVICE, serviceLabel, Label.STATE, "available").register(registry);
            Gauge ejected = Gauge.builder(SERVICE_INSTANCES, directory,
                            current -> current.instanceCount(value, ServiceDirectory.InstanceState.EJECTED))
                    .tags(Label.SERVICE, serviceLabel, Label.STATE, "ejected").register(registry);
            return new ServiceMeters(available, ejected);
        });
    }

    private void removeServiceMeters(String service) {
        ServiceMeters meters = serviceMeters.remove(service);
        if (meters != null) {
            remove(meters.available());
            remove(meters.ejected());
        }
    }

    private void remove(Meter meter) {
        registry.remove(meter);
    }

    @Override
    public void close() {
        circuitRegistration.run();
        directoryRegistration.run();
        configRegistration.run();
        dependencyRegistration.run();
    }

    private record CircuitMeters(AtomicReference<CircuitState> current, Meter closed, Meter open, Meter halfOpen) {
    }

    private record ServiceMeters(Meter available, Meter ejected) {
    }
}
