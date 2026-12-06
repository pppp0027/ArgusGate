package com.pppp.argusgate.core.registry;

import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import com.pppp.argusgate.core.resilience.AttemptOutcome;

/** One attempt's endpoint and health generation. Its result or release is accepted at most once. */
public final class InstanceSelection {

    private final UpstreamInstance instance;
    private final boolean probe;
    private final InstanceHealthState health;
    private final long generation;
    private final AtomicBoolean settled = new AtomicBoolean();

    InstanceSelection(UpstreamInstance instance, boolean probe, InstanceHealthState health, long generation) {
        this.instance = instance;
        this.probe = probe;
        this.health = health;
        this.generation = generation;
    }

    public UpstreamInstance instance() { return instance; }
    public boolean probe() { return probe; }
    public InstanceHealthState health() { return health; }

    Optional<InstanceHealthEvent> record(AttemptOutcome outcome, Instant now, InstanceHealthSettings settings) {
        return settled.compareAndSet(false, true)
                ? health.record(probe, generation, outcome, now, settings) : Optional.empty();
    }
}
