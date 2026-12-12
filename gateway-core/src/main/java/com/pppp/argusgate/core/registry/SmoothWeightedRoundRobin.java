package com.pppp.argusgate.core.registry;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;

/** Pure SWRR state; its owner serializes update and selection for a single service. */
public final class SmoothWeightedRoundRobin {

    private final Map<String, BigDecimal> currentWeights = new HashMap<>();
    // Each instance belongs to just one version. Only all-version traffic overlaps these pools.
    private final Map<String, BigDecimal> versionWeights = new HashMap<>();
    private List<UpstreamInstance> instances = List.of();
    private List<BigDecimal> weights = List.of();

    /** Drops the retained score for one instance, for example after its service version changes. */
    public void reset(String instanceId) {
        currentWeights.remove(instanceId);
        versionWeights.remove(instanceId);
    }

    public void update(List<UpstreamInstance> latest) {
        instances = latest.stream().sorted(Comparator.comparing(UpstreamInstance::instanceId)).toList();
        List<BigDecimal> nextWeights = new ArrayList<>(instances.size());
        Map<String, BigDecimal> retained = new HashMap<>();
        for (UpstreamInstance instance : instances) {
            if (!instance.selectable()) {
                throw new IllegalArgumentException("SWRR requires selectable instances");
            }
            // Decimal arithmetic also covers finite weights whose double sum would overflow.
            BigDecimal weight = BigDecimal.valueOf(instance.weight());
            nextWeights.add(weight);
            retained.put(instance.instanceId(), currentWeights.getOrDefault(instance.instanceId(), BigDecimal.ZERO));
        }
        versionWeights.keySet().retainAll(retained.keySet());
        currentWeights.clear();
        currentWeights.putAll(retained);
        weights = List.copyOf(nextWeights);
    }

    /**
     * Picks one instance among those accepted by the predicate. Ineligible instances neither gain
     * current weight nor have it reduced, so they rejoin the distribution at their retained state.
     */
    public Optional<UpstreamInstance> select(Predicate<UpstreamInstance> eligible) {
        return select(eligible, currentWeights);
    }

    Optional<UpstreamInstance> selectVersioned(Predicate<UpstreamInstance> eligible) {
        return select(eligible, versionWeights);
    }

    private Optional<UpstreamInstance> select(Predicate<UpstreamInstance> eligible,
                                               Map<String, BigDecimal> scores) {
        UpstreamInstance selected = null;
        BigDecimal greatest = null;
        BigDecimal eligibleTotal = BigDecimal.ZERO;
        for (int i = 0; i < instances.size(); i++) {
            UpstreamInstance instance = instances.get(i);
            if (!eligible.test(instance)) {
                continue;
            }
            BigDecimal weight = weights.get(i);
            BigDecimal current = scores.getOrDefault(instance.instanceId(), BigDecimal.ZERO).add(weight);
            scores.put(instance.instanceId(), current);
            eligibleTotal = eligibleTotal.add(weight);
            if (greatest == null || current.compareTo(greatest) > 0) {
                greatest = current;
                selected = instance;
            }
        }
        if (selected != null) {
            scores.put(selected.instanceId(), greatest.subtract(eligibleTotal));
        }
        return Optional.ofNullable(selected);
    }

    public Optional<UpstreamInstance> select() {
        return select(instance -> true);
    }
}
