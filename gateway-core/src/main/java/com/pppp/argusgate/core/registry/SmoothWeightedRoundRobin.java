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
    private List<UpstreamInstance> instances = List.of();
    private List<BigDecimal> weights = List.of();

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
        currentWeights.clear();
        currentWeights.putAll(retained);
        weights = List.copyOf(nextWeights);
    }

    /**
     * Picks one instance among those accepted by the predicate. Ineligible instances neither gain
     * current weight nor have it reduced, so they rejoin the distribution at their retained state.
     */
    public Optional<UpstreamInstance> select(Predicate<UpstreamInstance> eligible) {
        UpstreamInstance selected = null;
        BigDecimal greatest = null;
        BigDecimal eligibleTotal = BigDecimal.ZERO;
        for (int i = 0; i < instances.size(); i++) {
            UpstreamInstance instance = instances.get(i);
            if (!eligible.test(instance)) {
                continue;
            }
            BigDecimal weight = weights.get(i);
            BigDecimal current = currentWeights.get(instance.instanceId()).add(weight);
            currentWeights.put(instance.instanceId(), current);
            eligibleTotal = eligibleTotal.add(weight);
            if (greatest == null || current.compareTo(greatest) > 0) {
                greatest = current;
                selected = instance;
            }
        }
        if (selected != null) {
            currentWeights.put(selected.instanceId(), greatest.subtract(eligibleTotal));
        }
        return Optional.ofNullable(selected);
    }

    public Optional<UpstreamInstance> select() {
        return select(instance -> true);
    }
}
