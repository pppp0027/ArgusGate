package com.pppp.argusgate.core.lifecycle;

/**
 * Process lifecycle as observed by health checks. The business server owns the transitions;
 * no dependency check can move this state.
 */
public final class GatewayLifecycleState {

    public enum Phase {
        STARTING,
        RUNNING,
        STOPPING,
        STOPPED
    }

    private volatile Phase phase = Phase.STARTING;

    public synchronized void running() {
        if (phase != Phase.STOPPING && phase != Phase.STOPPED) {
            phase = Phase.RUNNING;
        }
    }

    public synchronized void stopping() {
        if (phase != Phase.STOPPED) {
            phase = Phase.STOPPING;
        }
    }

    public synchronized void stopped() {
        phase = Phase.STOPPED;
    }

    public Phase phase() {
        return phase;
    }

    public boolean acceptingTraffic() {
        return phase == Phase.RUNNING;
    }

    public boolean shuttingDown() {
        Phase current = phase;
        return current == Phase.STOPPING || current == Phase.STOPPED;
    }
}
