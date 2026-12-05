package com.pppp.argusgate.core.registry;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Pure SWRR state; its owner serializes update and selection for a single service. */
public final class SmoothWeightedRoundRobin {

    private final Map<String, BigDecimal> currentWeights = new HashMap<>();
    private List<UpstreamInstance> instances = List.of();
    private List<BigDecimal> weights = List.of();
    private BigDecimal totalWeight = BigDecimal.ZERO;

    public void update(List<UpstreamInstance> latest) {
        instances = latest.stream().sorted(Comparator.comparing(UpstreamInstance::instanceId)).toList();
        List<BigDecimal> nextWeights = new ArrayList<>(instances.size());
        BigDecimal total = BigDecimal.ZERO;
        Map<String, BigDecimal> retained = new HashMap<>();
        for (UpstreamInstance instance : instances) {
            if (!instance.selectable()) {
                throw new IllegalArgumentException("SWRR requires selectable instances");
            }
            // Decimal arithmetic also covers finite weights whose double sum would overflow.
            BigDecimal weight = BigDecimal.valueOf(instance.weight());
            nextWeights.add(weight);
            total = total.add(weight);
            retained.put(instance.instanceId(), currentWeights.getOrDefault(instance.instanceId(), BigDecimal.ZERO));
        }
        currentWeights.clear();
        currentWeights.putAll(retained);
        weights = List.copyOf(nextWeights);
        totalWeight = total;
    }

    public Optional<UpstreamInstance> select() {
        UpstreamInstance selected = null;
        BigDecimal greatest = null;
        for (int i = 0; i < instances.size(); i++) {
            UpstreamInstance instance = instances.get(i);
            BigDecimal current = currentWeights.get(instance.instanceId()).add(weights.get(i));
            currentWeights.put(instance.instanceId(), current);
            if (greatest == null || current.compareTo(greatest) > 0) {
                greatest = current;
                selected = instance;
            }
        }
        if (selected != null) {
            currentWeights.put(selected.instanceId(), greatest.subtract(totalWeight));
        }
        return Optional.ofNullable(selected);
    }
}
