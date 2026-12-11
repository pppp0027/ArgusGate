package com.pppp.argusgate.demo.dubbo;

import com.pppp.argusgate.sdk.config.ArgusGateSdkProperties;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Holds and validates only the demo Dubbo export settings. */
@ConfigurationProperties("argusgate.demo.dubbo")
public class DemoDubboProperties {

    private boolean enabled;
    private int port = 20880;
    private String serviceName = "demo-dubbo-provider";

    void validate(ArgusGateSdkProperties sdk, String httpServiceName) {
        if (!sdk.isEnabled()) {
            throw new IllegalArgumentException("argusgate.demo.dubbo requires argusgate.sdk.enabled=true");
        }
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("argusgate.demo.dubbo.port must be between 1 and 65535");
        }
        if (serviceName == null || !serviceName.matches("[A-Za-z0-9._-]+")) {
            throw new IllegalArgumentException("argusgate.demo.dubbo.service-name must contain safe service name characters");
        }
        if (serviceName.equals(httpServiceName)) {
            throw new IllegalArgumentException("argusgate.demo.dubbo.service-name must differ from the HTTP service name");
        }
    }

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public int getPort() { return port; }
    public void setPort(int port) { this.port = port; }
    public String getServiceName() { return serviceName; }
    public void setServiceName(String serviceName) { this.serviceName = serviceName; }
}
