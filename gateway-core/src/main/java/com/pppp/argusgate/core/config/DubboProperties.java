package com.pppp.argusgate.core.config;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** Startup-only bounds for the Dubbo execution infrastructure. */
@ConfigurationProperties(prefix = "argusgate.dubbo")
public class DubboProperties {
    private boolean enabled = true;
    private int coreThreads = 8;
    private int maxThreads = 32;
    private int queueCapacity = 128;
    private int maxReferences = 256;
    private Duration connectTimeout = Duration.ofSeconds(2);

    public void validate() {
        if (coreThreads < 1 || coreThreads > 256) {
            throw new IllegalArgumentException("argusgate.dubbo.core-threads must be between 1 and 256");
        }
        if (maxThreads < coreThreads || maxThreads > 512) {
            throw new IllegalArgumentException("argusgate.dubbo.max-threads must be between core-threads and 512");
        }
        if (queueCapacity < 0 || queueCapacity > 10000) {
            throw new IllegalArgumentException("argusgate.dubbo.queue-capacity must be between 0 and 10000");
        }
        if (maxReferences < 1 || maxReferences > 10000) {
            throw new IllegalArgumentException("argusgate.dubbo.max-references must be between 1 and 10000");
        }
        if (connectTimeout == null || connectTimeout.compareTo(Duration.ofMillis(1)) < 0
                || connectTimeout.compareTo(Duration.ofSeconds(30)) > 0) {
            throw new IllegalArgumentException("argusgate.dubbo.connect-timeout must be between 1ms and 30s");
        }
    }

    public boolean getEnabled() { return enabled; }
    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public int getCoreThreads() { return coreThreads; }
    public void setCoreThreads(int coreThreads) { this.coreThreads = coreThreads; }
    public int getMaxThreads() { return maxThreads; }
    public void setMaxThreads(int maxThreads) { this.maxThreads = maxThreads; }
    public int getQueueCapacity() { return queueCapacity; }
    public void setQueueCapacity(int queueCapacity) { this.queueCapacity = queueCapacity; }
    public int getMaxReferences() { return maxReferences; }
    public void setMaxReferences(int maxReferences) { this.maxReferences = maxReferences; }
    public Duration getConnectTimeout() { return connectTimeout; }
    public void setConnectTimeout(Duration connectTimeout) { this.connectTimeout = connectTimeout; }
}
