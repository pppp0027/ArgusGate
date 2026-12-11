package com.pppp.argusgate.core.invoker.dubbo;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * Immutable validity view derived from one config snapshot and one directory read. The cache uses
 * it to mark retirement and to decide whether a brand-new entry may be created; it is never
 * re-read per acquire, so in-flight requests keep the authority of their fixed snapshot.
 *
 * <p>Route identity deliberately excludes the method and the fixed attempt timeout: the key's
 * timeout only distinguishes Reference configuration, and an entry made stale by a timeout change
 * is still a usable Reference that LRU reclaims. A route disappearing or changing interface,
 * group or version retires every key for that target; an instance disappearing retires only keys
 * whose address is gone and carries no config version.
 */
record ReferenceRetirementView(long version, Map<String, Set<RouteIdentity>> routes,
                               Map<String, Set<InstanceAddress>> instances) {

    enum Validity { VALID, ROUTE_RETIRED, INSTANCE_RETIRED }

    record RouteIdentity(String interfaceName, String group, String version) { }

    record InstanceAddress(String host, int port) { }

    ReferenceRetirementView {
        routes = copy(routes);
        instances = copy(instances);
    }

    Validity judge(DubboReferenceCache.Key key) {
        Set<RouteIdentity> serviceRoutes = routes.get(key.service());
        if (serviceRoutes == null
                || !serviceRoutes.contains(new RouteIdentity(key.interfaceName(), key.group(), key.version()))) {
            return Validity.ROUTE_RETIRED;
        }
        Set<InstanceAddress> serviceInstances = instances.get(key.service());
        if (serviceInstances == null
                || !serviceInstances.contains(new InstanceAddress(key.host(), key.port()))) {
            return Validity.INSTANCE_RETIRED;
        }
        return Validity.VALID;
    }

    private static <T> Map<String, Set<T>> copy(Map<String, Set<T>> source) {
        Map<String, Set<T>> copy = new HashMap<>();
        source.forEach((service, values) -> copy.put(service, Set.copyOf(values)));
        return Map.copyOf(copy);
    }
}
