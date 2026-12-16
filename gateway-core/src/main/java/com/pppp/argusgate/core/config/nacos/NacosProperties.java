package com.pppp.argusgate.core.config.nacos;

import java.net.URI;
import java.time.Duration;
import java.util.Properties;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("argusgate.nacos")
public class NacosProperties {
    private boolean enabled;
    private String serverAddr = "127.0.0.1:8848";
    private String namespace = "public";
    private String username = "";
    private String password = "";
    private final Config config = new Config();
    private final Discovery discovery = new Discovery();

    public void validate() {
        text(serverAddr, "server-addr");
        for (String address : serverAddr.split(",", -1)) {
            try {
                URI uri = URI.create("http://" + address.trim());
                if (uri.getHost() == null || uri.getPort() < 1 || uri.getPort() > 65535
                        || uri.getRawUserInfo() != null || !uri.getRawPath().isEmpty()
                        || uri.getRawQuery() != null || uri.getRawFragment() != null) {
                    throw new IllegalArgumentException();
                }
            } catch (IllegalArgumentException exception) {
                throw new IllegalArgumentException("argusgate.nacos.server-addr must contain host:port addresses");
            }
        }
        text(namespace, "namespace");
        text(config.dataId, "config.data-id");
        text(config.group, "config.group");
        text(discovery.group, "discovery.group");
        text(username, "username");
        text(password, "password");
        duration(config.timeout, "config.timeout");
        duration(discovery.initialRetryDelay, "discovery.initial-retry-delay");
        duration(discovery.maxRetryDelay, "discovery.max-retry-delay");
        duration(discovery.reconcileInterval, "discovery.reconcile-interval");
        if (discovery.initialRetryDelay.compareTo(discovery.maxRetryDelay) > 0) {
            throw new IllegalArgumentException("argusgate.nacos.discovery.max-retry-delay must be at least initial-retry-delay");
        }
        if (!Double.isFinite(discovery.jitter) || discovery.jitter < 0 || discovery.jitter > 1) {
            throw new IllegalArgumentException("argusgate.nacos.discovery.jitter must be between 0 and 1");
        }
    }

    private static void text(String value, String name) {
        if (value == null || value.isBlank() || value.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("argusgate.nacos." + name + " must be nonblank without control characters");
        }
    }

    private static void duration(Duration value, String name) {
        try {
            if (value == null || value.isNegative() || value.toMillis() < 1 || value.compareTo(Duration.ofMinutes(5)) > 0) {
                throw new IllegalArgumentException("argusgate.nacos." + name + " must be between 1ms and 5m");
            }
        } catch (ArithmeticException exception) {
            throw new IllegalArgumentException("argusgate.nacos." + name + " is too large");
        }
    }

    public Properties clientProperties() {
        validate();
        Properties result = new Properties();
        result.setProperty("serverAddr", serverAddr);
        result.setProperty("namespace", namespace);
        result.setProperty("username", username);
        result.setProperty("password", password);
        result.setProperty("namingLoadCacheAtStart", "false");
        result.setProperty("namingPushEmptyProtection", "false");
        // Bound every naming query (including degraded reconciliation) to at most three seconds.
        result.setProperty("namingRequestTimeout", "3000");
        return result;
    }

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean value) { enabled = value; }
    public String getServerAddr() { return serverAddr; }
    public void setServerAddr(String value) { serverAddr = value; }
    public String getNamespace() { return namespace; }
    public void setNamespace(String value) { namespace = value; }
    public String getUsername() { return username; }
    public void setUsername(String value) { username = value; }
    public String getPassword() { return password; }
    public void setPassword(String value) { password = value; }
    public Config getConfig() { return config; }
    public Discovery getDiscovery() { return discovery; }

    public static class Config {
        private String dataId = "argusgate-gateway.json";
        private String group = "ARGUSGATE";
        private Duration timeout = Duration.ofSeconds(5);
        public String getDataId() { return dataId; }
        public void setDataId(String value) { dataId = value; }
        public String getGroup() { return group; }
        public void setGroup(String value) { group = value; }
        public Duration getTimeout() { return timeout; }
        public void setTimeout(Duration value) { timeout = value; }
    }

    public static class Discovery {
        private String group = "DEFAULT_GROUP";
        private Duration initialRetryDelay = Duration.ofSeconds(1);
        private Duration maxRetryDelay = Duration.ofSeconds(30);
        private Duration reconcileInterval = Duration.ofSeconds(15);
        private double jitter = 0.2;
        public String getGroup() { return group; }
        public void setGroup(String value) { group = value; }
        public Duration getInitialRetryDelay() { return initialRetryDelay; }
        public void setInitialRetryDelay(Duration value) { initialRetryDelay = value; }
        public Duration getMaxRetryDelay() { return maxRetryDelay; }
        public void setMaxRetryDelay(Duration value) { maxRetryDelay = value; }
        public Duration getReconcileInterval() { return reconcileInterval; }
        public void setReconcileInterval(Duration value) { reconcileInterval = value; }
        public double getJitter() { return jitter; }
        public void setJitter(double value) { jitter = value; }
    }
}
