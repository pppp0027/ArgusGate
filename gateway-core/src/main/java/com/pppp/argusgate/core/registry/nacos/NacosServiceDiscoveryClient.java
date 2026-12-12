package com.pppp.argusgate.core.registry.nacos;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

import com.alibaba.nacos.api.naming.NamingService;
import com.alibaba.nacos.api.naming.listener.EventListener;
import com.alibaba.nacos.api.naming.listener.NamingEvent;
import com.alibaba.nacos.api.naming.pojo.Instance;
import com.pppp.argusgate.core.registry.ServiceDiscoveryClient;
import com.pppp.argusgate.core.registry.ServiceVersionStatus;
import com.pppp.argusgate.core.registry.UpstreamInstance;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class NacosServiceDiscoveryClient implements ServiceDiscoveryClient {

    private static final Logger LOG = LoggerFactory.getLogger(NacosServiceDiscoveryClient.class);
    private final NamingService client;
    private final String group;
    private final Map<String, IdentityHashMap<Consumer<List<UpstreamInstance>>, EventListener>> listeners =
            new LinkedHashMap<>();
    private boolean closed;

    public NacosServiceDiscoveryClient(NamingService client, String group) {
        this.client = Objects.requireNonNull(client);
        if (group == null || group.isBlank()) {
            throw new IllegalArgumentException("discovery group must not be blank");
        }
        this.group = group;
    }

    @Override
    public synchronized void subscribe(String service, Consumer<List<UpstreamInstance>> listener) {
        requireOpen();
        Objects.requireNonNull(listener);
        IdentityHashMap<Consumer<List<UpstreamInstance>>, EventListener> serviceListeners =
                listeners.computeIfAbsent(service, ignored -> new IdentityHashMap<>());
        if (serviceListeners.containsKey(listener)) {
            return;
        }
        EventListener sdkListener = event -> {
            if (event instanceof NamingEvent namingEvent) {
                try {
                    List<Instance> instances = namingEvent.getInstances();
                    if (instances != null) {
                        listener.accept(convert(service, instances));
                    }
                } catch (RuntimeException exception) {
                    LOG.warn("discovery instance event rejected");
                }
            }
        };
        serviceListeners.put(listener, sdkListener);
        try {
            client.subscribe(service, group, sdkListener);
        } catch (Exception exception) {
            serviceListeners.remove(listener);
            if (serviceListeners.isEmpty()) {
                listeners.remove(service);
            }
            try {
                client.unsubscribe(service, group, sdkListener);
            } catch (Exception ignored) {
                // Best effort rollback; the SDK is also shut down when this adapter closes.
            }
            throw failure("subscribe");
        }
    }

    @Override
    public synchronized void unsubscribe(String service, Consumer<List<UpstreamInstance>> listener) {
        IdentityHashMap<Consumer<List<UpstreamInstance>>, EventListener> serviceListeners = listeners.get(service);
        EventListener sdkListener = serviceListeners == null ? null : serviceListeners.remove(listener);
        if (serviceListeners != null && serviceListeners.isEmpty()) {
            listeners.remove(service);
        }
        if (sdkListener != null) {
            try {
                client.unsubscribe(service, group, sdkListener);
            } catch (Exception exception) {
                throw failure("unsubscribe");
            }
        }
    }

    @Override
    public List<UpstreamInstance> instances(String service) {
        synchronized (this) {
            requireOpen();
        }
        try {
            // Do not ask the SDK to filter health: the gateway validates every received instance.
            List<Instance> instances = client.getAllInstances(service, group, false);
            if (instances == null) {
                throw failure("instances");
            }
            return convert(service, instances);
        } catch (Exception exception) {
            throw failure("instances");
        }
    }

    @Override
    public synchronized boolean connected() {
        if (closed) {
            return false;
        }
        try {
            return "UP".equals(client.getServerStatus());
        } catch (Exception exception) {
            throw failure("connection status");
        }
    }

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        boolean failed = false;
        for (var entry : listeners.entrySet()) {
            for (EventListener listener : entry.getValue().values()) {
                try {
                    client.unsubscribe(entry.getKey(), group, listener);
                } catch (Exception exception) {
                    failed = true;
                }
            }
        }
        listeners.clear();
        try {
            client.shutDown();
        } catch (Exception exception) {
            failed = true;
        }
        if (failed) {
            throw failure("close");
        }
    }

    private List<UpstreamInstance> convert(String service, List<Instance> instances) {
        List<UpstreamInstance> result = new ArrayList<>();
        int rejected = 0;
        int invalidVersion = 0;
        for (Instance instance : instances) {
            try {
                if (instance == null) {
                    rejected++;
                    continue;
                }
                Map<String, String> metadata = instance.getMetadata();
                String scheme = metadata == null ? "http" : metadata.getOrDefault("scheme", "http");
                ServiceVersionStatus versionStatus = ServiceVersionStatus.classify(
                        metadata == null ? null : metadata.get(ServiceVersionStatus.METADATA_KEY));
                String serviceVersion = versionStatus == ServiceVersionStatus.VALID
                        ? metadata.get(ServiceVersionStatus.METADATA_KEY) : null;
                if (versionStatus == ServiceVersionStatus.INVALID) {
                    invalidVersion++;
                }
                String id = instance.getInstanceId();
                if (id == null || id.isBlank()) {
                    id = service + ":" + instance.getClusterName() + ":" + instance.getIp() + ":" + instance.getPort();
                }
                UpstreamInstance converted = new UpstreamInstance(service, id, instance.getIp(), instance.getPort(),
                        instance.getWeight(), instance.isHealthy(), instance.isEnabled(), scheme,
                        versionStatus, serviceVersion);
                if (converted.selectable()) {
                    result.add(converted);
                } else {
                    rejected++;
                }
            } catch (RuntimeException exception) {
                rejected++;
            }
        }
        if (rejected > 0) {
            LOG.warn("discovery SDK instances filtered rejectedCount={}", rejected);
        }
        if (invalidVersion > 0) {
            LOG.warn("discovery instances with invalid service version excludedFromGrayCount={}", invalidVersion);
        }
        return result.stream().sorted(java.util.Comparator.comparing(UpstreamInstance::instanceId)).toList();
    }

    private void requireOpen() {
        if (closed) {
            throw failure("client is closed");
        }
    }

    private static IllegalStateException failure(String operation) {
        // Deliberately omit the SDK exception, its message and its cause (which may contain credentials).
        return new IllegalStateException("discovery " + operation + " failed");
    }
}
