package com.pppp.argusgate.core.observability.micrometer;

import com.pppp.argusgate.core.resilience.CircuitBreakerRegistry.StateView;
import com.pppp.argusgate.core.resilience.CircuitState;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import static com.pppp.argusgate.core.observability.MetricsContract.CIRCUIT_STATE;
import static com.pppp.argusgate.core.observability.MetricsContract.CIRCUIT_TRANSITIONS;
import static org.assertj.core.api.Assertions.assertThat;

class CircuitMetricsTest {

    private static final String ROUTE = "route";

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final CircuitMetrics metrics = new CircuitMetrics(registry, () -> false);

    @Test
    void olderInitialSnapshotCannotOverwriteANewerTransitionAppliedDuringRegistration() {
        metrics.applyInitial(view(1, CircuitState.CLOSED, 0));
        assertThat(state(CircuitState.CLOSED)).isEqualTo(1.0);
        assertThat(state(CircuitState.OPEN)).isZero();

        metrics.transitioned(view(1, CircuitState.OPEN, 1), CircuitState.CLOSED, "failure_rate_threshold");
        assertThat(state(CircuitState.OPEN)).isEqualTo(1.0);
        assertThat(state(CircuitState.CLOSED)).isZero();

        // The registration snapshot was read before the transition but applied after it.
        metrics.applyInitial(view(1, CircuitState.CLOSED, 0));
        assertThat(state(CircuitState.OPEN)).isEqualTo(1.0);
        assertThat(state(CircuitState.CLOSED)).isZero();

        metrics.transitioned(view(1, CircuitState.CLOSED, 2), CircuitState.OPEN, "probe_succeeded");
        assertThat(state(CircuitState.CLOSED)).isEqualTo(1.0);
        assertThat(registry.get(CIRCUIT_TRANSITIONS).tag("from_state", "closed").tag("to_state", "open")
                .counter().count()).isEqualTo(1.0);
        assertThat(registry.get(CIRCUIT_TRANSITIONS).tag("from_state", "open").tag("to_state", "closed")
                .counter().count()).isEqualTo(1.0);
    }

    @Test
    void lateEventsFromARemovedLifecycleCannotRecreateOrDeleteANewerGauge() {
        metrics.registered(view(2, CircuitState.OPEN, 1));
        assertThat(registry.find(CIRCUIT_STATE).gauges()).hasSize(3);
        assertThat(state(CircuitState.OPEN)).isEqualTo(1.0);

        metrics.removed(ROUTE, 2);
        assertThat(registry.find(CIRCUIT_STATE).gauges()).isEmpty();

        // Late notifications for the removed lifecycle stay tombstoned.
        metrics.applyInitial(view(2, CircuitState.CLOSED, 0));
        metrics.registered(view(1, CircuitState.CLOSED, 0));
        assertThat(registry.find(CIRCUIT_STATE).gauges()).isEmpty();

        metrics.registered(view(3, CircuitState.HALF_OPEN, 0));
        assertThat(registry.find(CIRCUIT_STATE).gauges()).hasSize(3);
        assertThat(state(CircuitState.HALF_OPEN)).isEqualTo(1.0);

        // A stale removal must not delete the newer lifecycle's gauges.
        metrics.removed(ROUTE, 2);
        assertThat(registry.find(CIRCUIT_STATE).gauges()).hasSize(3);
        assertThat(state(CircuitState.HALF_OPEN)).isEqualTo(1.0);

        metrics.removed(ROUTE, 3);
        assertThat(registry.find(CIRCUIT_STATE).gauges()).isEmpty();
    }

    @Test
    void aNewLifecycleReplacesThePreviousMetersInsteadOfAccumulatingThem() {
        metrics.applyInitial(view(1, CircuitState.CLOSED, 0));
        assertThat(registry.find(CIRCUIT_STATE).gauges()).hasSize(3);

        metrics.registered(view(2, CircuitState.OPEN, 0));
        assertThat(registry.find(CIRCUIT_STATE).gauges()).hasSize(3);
        assertThat(state(CircuitState.OPEN)).isEqualTo(1.0);
        assertThat(state(CircuitState.CLOSED)).isZero();
    }

    private double state(CircuitState state) {
        return registry.get(CIRCUIT_STATE).tag("route", ROUTE).tag("state", state.logValue()).gauge().value();
    }

    private static StateView view(long lifecycle, CircuitState state, long generation) {
        return new StateView(ROUTE, lifecycle, state, generation);
    }
}
