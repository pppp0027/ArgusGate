package com.pppp.argusgate.core.registry;

import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class ServiceDirectory {

    private static final Logger LOG = LoggerFactory.getLogger(ServiceDirectory.class);
    private static final Comparator<UpstreamInstance> ORDER = Comparator.comparing(UpstreamInstance::instanceId)
            .thenComparing(UpstreamInstance::host).thenComparingInt(UpstreamInstance::port)
            .thenComparing(UpstreamInstance::scheme).thenComparingDouble(UpstreamInstance::weight);
    private final ConcurrentHashMap<String, Entry> services = new ConcurrentHashMap<>();

    public void replace(String service, List<UpstreamInstance> instances) {
        if (service == null || !service.matches("[A-Za-z0-9._-]+")) {
            throw new IllegalArgumentException("discovery service name is invalid");
        }
        if (instances == null) {
            throw new IllegalArgumentException("discovery instance list must not be null");
        }
        Set<String> ids = new HashSet<>();
        List<UpstreamInstance> selectable = instances.stream()
                .filter(instance -> instance != null && service.equals(instance.serviceName()) && instance.selectable())
                .sorted(ORDER).filter(instance -> ids.add(instance.instanceId())).toList();
        if (selectable.size() != instances.size()) {
            LOG.warn("discovery instances filtered rejectedCount={}", instances.size() - selectable.size());
        }
        services.compute(service, (name, current) -> {
            Entry entry = current == null ? new Entry() : current;
            entry.replace(selectable);
            return entry;
        });
    }

    public List<UpstreamInstance> instances(String service) {
        Entry entry = services.get(service);
        return entry == null ? List.of() : entry.instances;
    }

    public Optional<UpstreamInstance> select(String service) {
        Entry entry = services.get(service);
        return entry == null ? Optional.empty() : entry.select();
    }

    public void remove(String service) {
        services.remove(service);
    }

    private static final class Entry {
        private volatile List<UpstreamInstance> instances = List.of();
        private final SmoothWeightedRoundRobin selector = new SmoothWeightedRoundRobin();

        private synchronized void replace(List<UpstreamInstance> latest) {
            selector.update(latest);
            instances = latest;
        }

        private synchronized Optional<UpstreamInstance> select() {
            // Read the current selector under the same lock as replacement, never a captured old list.
            return selector.select();
        }
    }
}
