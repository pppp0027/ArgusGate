package com.pppp.argusgate.center.config;

import java.net.URI;
import java.time.Duration;
import java.util.Properties;
import java.util.Set;

import com.alibaba.nacos.api.PropertyKeyConst;
import com.pppp.argusgate.model.config.GatewayConfigCapabilities;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("argusgate.center")
public class CenterProperties {

    private static final int MAX_ADMIN_HASH_LENGTH = 64;
    private String adminTokenHash = "";
    private String actor = "admin";
    private final Nacos nacos = new Nacos();
    private final Publish publish = new Publish();
    private final Capabilities gatewayCapabilities = new Capabilities();

    public void validate() {
        if (adminTokenHash == null || !adminTokenHash.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("argusgate.center.admin-token-hash must be 64 lowercase hexadecimal characters");
        }
        if (actor == null || actor.isBlank() || actor.length() > 64
                || !actor.matches("[A-Za-z0-9._@:-]+")) {
            throw new IllegalArgumentException("argusgate.center.actor must be 1-64 safe characters");
        }
        nacos.validate();
        publish.validate();
    }

    public GatewayConfigCapabilities toCapabilities() {
        return new GatewayConfigCapabilities(gatewayCapabilities.serviceDiscovery,
                gatewayCapabilities.rateLimit, gatewayCapabilities.dubbo,
                gatewayCapabilities.llm, gatewayCapabilities.llmProviderIds);
    }

    public String getAdminTokenHash() { return adminTokenHash; }
    public void setAdminTokenHash(String value) { adminTokenHash = value; }
    public String getActor() { return actor; }
    public void setActor(String value) { actor = value; }
    public Nacos getNacos() { return nacos; }
    public Publish getPublish() { return publish; }
    public Capabilities getGatewayCapabilities() { return gatewayCapabilities; }

    public static class Nacos {
        private String serverAddr = "127.0.0.1:8848";
        private String namespace = "public";
        private String username = "";
        private String password = "";
        private String dataId = "argusgate-gateway.json";
        private String group = "ARGUSGATE";
        private Duration timeout = Duration.ofSeconds(5);

        private void validate() {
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
                    throw new IllegalArgumentException("argusgate.center.nacos.server-addr must contain host:port addresses");
                }
            }
            text(namespace, "namespace");
            text(dataId, "data-id");
            text(group, "group");
            text(username, "username");
            text(password, "password");
            duration(timeout, "argusgate.center.nacos.timeout", Duration.ofMillis(1), Duration.ofMinutes(5));
        }

        public String getServerAddr() { return serverAddr; }
        public void setServerAddr(String value) { serverAddr = value; }
        public String getNamespace() { return namespace; }
        public void setNamespace(String value) { namespace = value; }
        public String getUsername() { return username; }
        public void setUsername(String value) { username = value; }
        public String getPassword() { return password; }
        public void setPassword(String value) { password = value; }
        public String getDataId() { return dataId; }
        public void setDataId(String value) { dataId = value; }
        public String getGroup() { return group; }
        public void setGroup(String value) { group = value; }
        public Duration getTimeout() { return timeout; }
        public void setTimeout(Duration value) { timeout = value; }

        public Properties clientProperties() {
            Properties properties = new Properties();
            properties.setProperty(PropertyKeyConst.SERVER_ADDR, serverAddr);
            properties.setProperty(PropertyKeyConst.NAMESPACE, namespace);
            properties.setProperty(PropertyKeyConst.USERNAME, username);
            properties.setProperty(PropertyKeyConst.PASSWORD, password);
            return properties;
        }
    }

    public static class Publish {
        private Duration pollInterval = Duration.ofSeconds(1);
        private Duration leaseDuration = Duration.ofSeconds(30);
        private int maxAttempts = 8;
        private Duration initialBackoff = Duration.ofSeconds(1);
        private Duration maxBackoff = Duration.ofSeconds(30);

        private void validate() {
            duration(pollInterval, "argusgate.center.publish.poll-interval", Duration.ofMillis(100), Duration.ofSeconds(60));
            duration(leaseDuration, "argusgate.center.publish.lease-duration", Duration.ofSeconds(1), Duration.ofMinutes(10));
            if (leaseDuration.compareTo(pollInterval) < 0) {
                throw new IllegalArgumentException("argusgate.center.publish.lease-duration must not be shorter than poll-interval");
            }
            if (maxAttempts < 1 || maxAttempts > 20) {
                throw new IllegalArgumentException("argusgate.center.publish.max-attempts must be between 1 and 20");
            }
            duration(initialBackoff, "argusgate.center.publish.initial-backoff", Duration.ofMillis(100), Duration.ofMinutes(1));
            duration(maxBackoff, "argusgate.center.publish.max-backoff", initialBackoff, Duration.ofMinutes(5));
        }

        public Duration getPollInterval() { return pollInterval; }
        public void setPollInterval(Duration value) { pollInterval = value; }
        public Duration getLeaseDuration() { return leaseDuration; }
        public void setLeaseDuration(Duration value) { leaseDuration = value; }
        public int getMaxAttempts() { return maxAttempts; }
        public void setMaxAttempts(int value) { maxAttempts = value; }
        public Duration getInitialBackoff() { return initialBackoff; }
        public void setInitialBackoff(Duration value) { initialBackoff = value; }
        public Duration getMaxBackoff() { return maxBackoff; }
        public void setMaxBackoff(Duration value) { maxBackoff = value; }
    }

    public static class Capabilities {
        private boolean serviceDiscovery = true;
        private boolean dubbo = true;
        private boolean rateLimit = true;
        private boolean llm;
        private Set<String> llmProviderIds = Set.of();

        public boolean isLlm() { return llm; }
        public void setLlm(boolean value) { llm = value; }
        public Set<String> getLlmProviderIds() { return llmProviderIds; }
        public void setLlmProviderIds(Set<String> value) { llmProviderIds = value; }

        public boolean isServiceDiscovery() { return serviceDiscovery; }
        public void setServiceDiscovery(boolean value) { serviceDiscovery = value; }
        public boolean isDubbo() { return dubbo; }
        public void setDubbo(boolean value) { dubbo = value; }
        public boolean isRateLimit() { return rateLimit; }
        public void setRateLimit(boolean value) { rateLimit = value; }
    }

    private static void text(String value, String name) {
        if (value == null || value.isBlank() || value.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("argusgate.center.nacos." + name
                    + " must be nonblank without control characters");
        }
    }

    private static void duration(Duration value, String name, Duration min, Duration max) {
        if (value == null || value.compareTo(min) < 0 || value.compareTo(max) > 0) {
            throw new IllegalArgumentException(name + " must be between "
                    + min.toMillis() + "ms and " + max.toMillis() + "ms");
        }
    }
}
