package com.pppp.argusgate.demo.registry;

import com.alibaba.nacos.api.naming.NamingService;
import com.alibaba.nacos.api.naming.pojo.Instance;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.web.context.WebServerInitializedEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.ConfigurableApplicationContext;

import java.util.Map;

public final class DemoNacosRegistration
        implements ApplicationListener<WebServerInitializedEvent>, DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(DemoNacosRegistration.class);

    private final DemoNacosProperties properties;
    private final DemoNacosConfiguration.NamingServiceFactory factory;
    private final ConfigurableApplicationContext context;
    private NamingService namingService;
    private Instance instance;
    private boolean closed;

    DemoNacosRegistration(DemoNacosProperties properties,
                          DemoNacosConfiguration.NamingServiceFactory factory,
                          ConfigurableApplicationContext context) {
        properties.validate();
        this.properties = properties;
        this.factory = factory;
        this.context = context;
    }

    @Override
    public synchronized void onApplicationEvent(WebServerInitializedEvent event) {
        if (closed || namingService != null || event.getApplicationContext() != context) {
            return;
        }
        int actualPort = event.getWebServer().getPort();
        Integer configuredPort = properties.getRegistration().getPort();
        if (actualPort < 1 || actualPort > 65535
                || (configuredPort != null && configuredPort != actualPort)) {
            throw new IllegalStateException(
                    "argusgate.nacos.registration.port must match the actual HTTP listening port");
        }
        Instance candidate = new Instance();
        candidate.setIp(properties.getRegistration().getIp());
        candidate.setPort(actualPort);
        candidate.setWeight(properties.getRegistration().getWeight());
        candidate.setEphemeral(true);
        candidate.setEnabled(true);
        candidate.setHealthy(true);
        candidate.setMetadata(Map.of("scheme", "http"));
        try {
            namingService = factory.create(properties.clientProperties());
            instance = candidate;
            namingService.registerInstance(properties.getRegistration().getServiceName(),
                    properties.getRegistration().getGroup(), instance);
            log.info("Demo Nacos registration ready service={} port={} weight={}",
                    properties.getRegistration().getServiceName(), actualPort, candidate.getWeight());
        } catch (Exception ignored) {
            // SDK exception text can contain credentials; expose only a fixed, safe reason.
            destroy();
            throw new IllegalStateException("Demo Nacos registration failed; client resources released");
        }
    }

    @Override
    public synchronized void destroy() {
        if (closed) {
            return;
        }
        closed = true;
        NamingService client = namingService;
        namingService = null;
        if (client == null) {
            return;
        }
        try {
            if (instance != null) {
                client.deregisterInstance(properties.getRegistration().getServiceName(),
                        properties.getRegistration().getGroup(), instance);
            }
        } catch (Exception ignored) {
            log.warn("Demo Nacos deregistration failed; closing client");
        } finally {
            instance = null;
            try {
                client.shutDown();
            } catch (Exception ignored) {
                log.warn("Demo Nacos client shutdown failed");
            }
        }
    }
}
