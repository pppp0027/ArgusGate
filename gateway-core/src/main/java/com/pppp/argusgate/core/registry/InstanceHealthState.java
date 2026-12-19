package com.pppp.argusgate.core.registry;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

import com.pppp.argusgate.core.resilience.AttemptOutcome;

/** Passive endpoint health; only the attempt holding the current probe generation can recover it. */
public final class InstanceHealthState {

    private final InstanceKey key;
    private int consecutiveFailures;
    private int ejectionCount;
    private Instant ejectedUntil;
    private String ejectionReason;
    private boolean probeInFlight;
    private boolean retired;
    private long generation;

    InstanceHealthState(InstanceKey key) {
        this.key = key;
    }

    public synchronized boolean isProbeEligible(Instant now) {
        return !retired && ejectedUntil != null && !now.isBefore(ejectedUntil) && !probeInFlight;
    }

    synchronized InstanceSelection select(UpstreamInstance instance) {
        return retired || ejectedUntil != null ? null : new InstanceSelection(instance, false, this, generation);
    }

    synchronized InstanceSelection claimProbe(UpstreamInstance instance, Instant now) {
        if (!isProbeEligible(now)) {
            return null;
        }
        probeInFlight = true;
        generation++;
        return new InstanceSelection(instance, true, this, generation);
    }

    synchronized Optional<InstanceHealthEvent> record(boolean probe, long attemptGeneration,
                                                      AttemptOutcome outcome, Instant now,
                                                      InstanceHealthSettings settings) {
        if (retired || attemptGeneration != generation || outcome == null
                || (probe && !probeInFlight) || (!probe && ejectedUntil != null)) {
            return Optional.empty();
        }
        if (outcome == AttemptOutcome.CANCELLED || outcome == AttemptOutcome.NOT_RECORDED) {
            if (probe) {
                probeInFlight = false;
            }
            return Optional.empty();
        }
        if (outcome == AttemptOutcome.SUCCESS) {
            consecutiveFailures = 0;
            ejectionCount = 0;
            if (probe) {
                probeInFlight = false;
                ejectedUntil = null;
                ejectionReason = null;
                generation++;
                return Optional.of(new InstanceHealthEvent(key, InstanceHealthEvent.Kind.RECOVERED,
                        "probe_succeeded", null));
            }
            return Optional.empty();
        }
        if (consecutiveFailures < Integer.MAX_VALUE) {
            consecutiveFailures++;
        }
        if (probe || consecutiveFailures >= settings.failureThreshold()) {
            Duration duration = ejectionDuration(settings, ejectionCount);
            ejectedUntil = now.plus(duration);
            if (ejectionCount < Integer.MAX_VALUE) {
                ejectionCount++;
            }
            probeInFlight = false;
            generation++;
            ejectionReason = probe ? "probe_failed" : "failure_threshold";
            return Optional.of(new InstanceHealthEvent(key, InstanceHealthEvent.Kind.EJECTED,
                    ejectionReason, ejectedUntil));
        }
        return Optional.empty();
    }

    private static Duration ejectionDuration(InstanceHealthSettings settings, int ejectionIndex) {
        Duration duration = settings.ejectionDuration();
        for (int i = 0; i < Math.min(ejectionIndex, 30)
                && duration.compareTo(settings.maxEjectionDuration()) < 0; i++) {
            duration = duration.multipliedBy(2);
        }
        return duration.compareTo(settings.maxEjectionDuration()) > 0
                ? settings.maxEjectionDuration() : duration;
    }

    public enum ProbeState { NONE, WAITING, ELIGIBLE, IN_FLIGHT }

    public record Snapshot(ServiceDirectory.InstanceState state, String ejectionReason,
                           Instant nextProbeAt, ProbeState probeState) { }

    synchronized Snapshot snapshot(Instant now) {
        if (ejectedUntil == null) {
            return new Snapshot(ServiceDirectory.InstanceState.AVAILABLE, null, null, ProbeState.NONE);
        }
        ProbeState probe = probeInFlight ? ProbeState.IN_FLIGHT
                : isProbeEligible(now) ? ProbeState.ELIGIBLE : ProbeState.WAITING;
        return new Snapshot(ServiceDirectory.InstanceState.EJECTED, ejectionReason, ejectedUntil, probe);
    }

    public synchronized void retire() {
        retired = true;
        probeInFlight = false;
        generation++;
    }

    public synchronized boolean isRetired() { return retired; }
    public synchronized Instant ejectedUntil() { return ejectedUntil; }
    public synchronized int consecutiveFailures() { return consecutiveFailures; }
    public synchronized int ejectionCount() { return ejectionCount; }
    public synchronized boolean probeInFlight() { return probeInFlight; }
    public InstanceKey key() { return key; }
}
