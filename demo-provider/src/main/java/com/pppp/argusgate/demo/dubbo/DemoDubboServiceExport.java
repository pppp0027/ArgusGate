package com.pppp.argusgate.demo.dubbo;

import org.apache.dubbo.common.utils.NetUtils;
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.config.ProtocolConfig;
import org.apache.dubbo.config.RegistryConfig;
import org.apache.dubbo.config.ServiceConfig;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;

/** Owns the programmatic Dubbo service and its isolated framework resources. */
final class DemoDubboServiceExport implements AutoCloseable {

    private final int configuredPort;
    private final DemoEchoService implementation;
    private FrameworkModel framework;
    private ServiceConfig<DemoEchoService> service;

    DemoDubboServiceExport(int configuredPort, DemoEchoService implementation) {
        this.configuredPort = configuredPort;
        this.implementation = implementation;
    }

    int export() {
        framework = new FrameworkModel();
        ApplicationModel applicationModel = framework.newApplication();
        ApplicationConfig application = new ApplicationConfig("argusgate-demo-dubbo");
        application.setQosEnable(false);
        ProtocolConfig protocol = new ProtocolConfig("dubbo");
        // Dubbo's -1 searches from 20880 and caches that port across applications.
        // Select an OS ephemeral port explicitly for isolated local tests instead.
        protocol.setPort(configuredPort == 0 ? NetUtils.getAvailablePort() : configuredPort);
        protocol.setThreads(8);
        protocol.setQueues(0);
        service = new ServiceConfig<>(applicationModel.getDefaultModule());
        service.setApplication(application);
        service.setRegistry(new RegistryConfig(RegistryConfig.NO_AVAILABLE));
        service.setRegister(false);
        service.setProtocol(protocol);
        service.setScope("remote");
        service.setInterface(DemoEchoService.class);
        service.setRef(implementation);
        service.export();
        return service.getExportedUrls().stream()
                .filter(url -> "dubbo".equals(url.getProtocol()))
                .mapToInt(url -> url.getPort())
                .filter(port -> port > 0 && port <= 65535)
                .findFirst().orElseThrow(() -> new IllegalStateException("Demo Dubbo export has no listening port"));
    }

    @Override
    public void close() {
        try {
            if (service != null) {
                service.unexport();
            }
        } finally {
            service = null;
            if (framework != null) {
                framework.destroy();
                framework = null;
            }
        }
    }
}
