package com.pppp.argusgate.demo.dubbo;

import com.alibaba.nacos.api.naming.NamingService;
import com.alibaba.nacos.api.naming.pojo.Instance;
import com.pppp.argusgate.demo.registry.DemoNacosConfiguration.NamingServiceFactory;
import com.pppp.argusgate.demo.registry.DemoNacosProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;

/** Adapts one ordinary Nacos naming client to the independent Dubbo service instance. */
final class DemoDubboRegistration {

    private static final Logger log = LoggerFactory.getLogger(DemoDubboRegistration.class);

    private final DemoNacosProperties properties;
    private final NamingServiceFactory factory;
    private final String serviceName;
    private NamingService client;
    private Instance instance;

    DemoDubboRegistration(DemoNacosProperties properties, NamingServiceFactory factory, String serviceName) {
        this.properties = properties;
        this.factory = factory;
        this.serviceName = serviceName;
    }

    void register(int actualPort) throws Exception {
        client = factory.create(properties.clientProperties());
        instance = new Instance();
        instance.setIp(properties.getRegistration().getIp());
        instance.setPort(actualPort);
        instance.setWeight(properties.getRegistration().getWeight());
        instance.setEphemeral(true);
        instance.setEnabled(true);
        instance.setHealthy(true);
        instance.setMetadata(Map.of("scheme", "dubbo"));
        client.registerInstance(serviceName, properties.getRegistration().getGroup(), instance);
    }

    void deregister() {
        Instance registered = instance;
        instance = null;
        if (client != null && registered != null) {
            try {
                client.deregisterInstance(serviceName, properties.getRegistration().getGroup(), registered);
            } catch (Exception ignored) {
                log.warn("Demo Dubbo deregistration failed; continuing resource cleanup");
            }
        }
    }

    void closeClient() {
        NamingService closing = client;
        client = null;
        if (closing != null) {
            try {
                closing.shutDown();
            } catch (Exception ignored) {
                log.warn("Demo Dubbo naming client shutdown failed");
            }
        }
    }
}
