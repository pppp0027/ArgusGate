package com.pppp.argusgate.core.management;

import com.pppp.argusgate.core.lifecycle.GatewayLifecycleState;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;

/**
 * Liveness is process and event-loop survival only. Dependency failures must not trigger a
 * restart; stopping the business server or leaving the running phase does.
 */
public final class GatewayLivenessHealthIndicator implements HealthIndicator {

    private final GatewayLifecycleState lifecycle;

    public GatewayLivenessHealthIndicator(GatewayLifecycleState lifecycle) {
        this.lifecycle = lifecycle;
    }

    @Override
    public Health health() {
        GatewayLifecycleState.Phase phase = lifecycle.phase();
        if (phase == GatewayLifecycleState.Phase.STOPPING || phase == GatewayLifecycleState.Phase.STOPPED) {
            return Health.down()
                    .withDetail("phase", phase.name().toLowerCase(java.util.Locale.ROOT))
                    .withDetail("reason", "shutting_down")
                    .build();
        }
        return Health.up()
                .withDetail("phase", phase.name().toLowerCase(java.util.Locale.ROOT))
                .build();
    }
}
