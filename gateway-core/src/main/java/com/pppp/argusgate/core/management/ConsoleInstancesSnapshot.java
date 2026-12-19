package com.pppp.argusgate.core.management;

import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

import com.pppp.argusgate.core.registry.InstanceHealthState;
import com.pppp.argusgate.core.registry.ServiceDirectory;
import com.pppp.argusgate.core.registry.ServiceSubscriptionCoordinator;

record ConsoleInstancesSnapshot(boolean discoveryEnabled, boolean degraded, Instant lastSuccessfulSync,
                                int page, int size, long total, List<Service> services) {
    record Service(String serviceName, Instant lastSuccessfulSync, int instanceCount, List<Instance> instances) { }

    record Instance(String instanceId, String address, String version, double weight, String protocol,
                    ServiceDirectory.InstanceState state, String ejectionReason, Instant nextProbeAt,
                    InstanceHealthState.ProbeState probeState) { }

    static ConsoleInstancesSnapshot read(Set<String> names, ServiceDirectory directory,
                                         ServiceSubscriptionCoordinator discovery, int page, int size) {
        var services = new ArrayList<Service>();
        long start = (long) (page - 1) * size;
        long end = start + size;
        long total = 0;
        for (String name : names.stream().sorted().toList()) {
            int limit = (int) Math.max(0, Math.min(size, end - total));
            var slice = directory.snapshot(name, Math.max(0, start - total), limit);
            // An empty service occupies one row so pending and empty subscriptions remain visible.
            long next = total + Math.max(1, slice.total());
            if (next > start && total < end) {
                var sync = discovery == null ? null : discovery.lastSuccessfulSync(name);
                services.add(new Service(name, sync, slice.total(), slice.instances().stream()
                        .map(ConsoleInstancesSnapshot::summarize).toList()));
            }
            total = next;
        }
        return new ConsoleInstancesSnapshot(discovery != null, discovery != null && discovery.degraded(),
                discovery == null ? null : discovery.lastSuccessfulSync(), page, size, total, services);
    }

    private static Instance summarize(ServiceDirectory.InstanceView view) {
        var instance = view.instance();
        var health = view.health();
        String host;
        try {
            // Discovery accepts URI-compatible inputs. Only export the parsed host component.
            host = new URI(instance.scheme(), null, instance.host(), instance.port(), null, null, null).getHost();
        } catch (URISyntaxException invalidAddress) {
            throw new IllegalStateException("Invalid directory address");
        }
        String address = host + ":" + instance.port();
        return new Instance(shortId(instance.instanceId()), address, instance.serviceVersion(), instance.weight(),
                instance.scheme(), health.state(), health.ejectionReason(), health.nextProbeAt(), health.probeState());
    }

    private static String shortId(String id) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(id.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 6);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
