package com.pppp.argusgate.demo.registry;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Properties;

@ConfigurationProperties("argusgate.nacos")
public class DemoNacosProperties {

    private boolean enabled;
    private String serverAddr = "127.0.0.1:8848";
    private String namespace = "public";
    private String username;
    private String password;
    private final Registration registration = new Registration();

    public void validate() {
        requireText(serverAddr, "server-addr");
        if (serverAddr.chars().anyMatch(Character::isWhitespace)
                || serverAddr.contains("@") || serverAddr.contains("/")
                || serverAddr.contains("?") || serverAddr.contains("#")) {
            throw invalid("server-addr", "must contain server host:port addresses only");
        }
        for (String address : serverAddr.split(",", -1)) {
            try {
                URI endpoint = URI.create("http://" + address);
                if (endpoint.getHost() == null || endpoint.getPort() < 1 || endpoint.getPort() > 65535) {
                    throw invalid("server-addr", "must contain server host:port addresses only");
                }
            } catch (IllegalArgumentException ignored) {
                throw invalid("server-addr", "must contain server host:port addresses only");
            }
        }
        requireText(namespace, "namespace");
        requireText(username, "username");
        requireText(password, "password");
        if (registration.serviceName == null
                || !registration.serviceName.matches("[A-Za-z0-9._-]+")) {
            throw invalid("registration.service-name", "must contain safe service name characters");
        }
        if (registration.group == null || !registration.group.matches("[A-Za-z0-9._-]{1,128}")) {
            throw invalid("registration.group", "must contain 1-128 safe group characters");
        }
        if (!isIpAddress(registration.ip)) {
            throw invalid("registration.ip", "must be an IPv4 or IPv6 literal");
        }
        if (registration.port != null && (registration.port < 1 || registration.port > 65535)) {
            throw invalid("registration.port", "must be between 1 and 65535 when supplied");
        }
        if (!Double.isFinite(registration.weight) || registration.weight <= 0) {
            throw invalid("registration.weight", "must be finite and positive");
        }
    }

    public Properties clientProperties() {
        Properties properties = new Properties();
        properties.setProperty("serverAddr", serverAddr);
        properties.setProperty("namespace", namespace);
        properties.setProperty("username", username);
        properties.setProperty("password", password);
        return properties;
    }

    private static boolean isIpAddress(String value) {
        if (value == null) {
            return false;
        }
        if (value.contains(":")) {
            if (!value.matches("[0-9a-fA-F:.]+")) {
                return false;
            }
            try {
                InetAddress.getByName(value); // Literal-only input; no DNS lookup.
                return true;
            } catch (UnknownHostException ignored) {
                return false;
            }
        }
        String[] parts = value.split("\\.", -1);
        if (parts.length != 4) {
            return false;
        }
        for (String part : parts) {
            if (!part.matches("0|[1-9][0-9]{0,2}") || Integer.parseInt(part) > 255) {
                return false;
            }
        }
        return true;
    }

    private static void requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw invalid(field, "is required when enabled");
        }
    }

    private static IllegalArgumentException invalid(String field, String reason) {
        return new IllegalArgumentException("argusgate.nacos." + field + " " + reason);
    }

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public String getServerAddr() { return serverAddr; }
    public void setServerAddr(String serverAddr) { this.serverAddr = serverAddr; }
    public String getNamespace() { return namespace; }
    public void setNamespace(String namespace) { this.namespace = namespace; }
    public String getUsername() { return username; }
    public void setUsername(String username) { this.username = username; }
    public String getPassword() { return password; }
    public void setPassword(String password) { this.password = password; }
    public Registration getRegistration() { return registration; }

    public static class Registration {
        private String serviceName = "demo-provider";
        private String group = "DEFAULT_GROUP";
        private String ip = "127.0.0.1";
        private Integer port;
        private double weight = 1.0;

        public String getServiceName() { return serviceName; }
        public void setServiceName(String serviceName) { this.serviceName = serviceName; }
        public String getGroup() { return group; }
        public void setGroup(String group) { this.group = group; }
        public String getIp() { return ip; }
        public void setIp(String ip) { this.ip = ip; }
        public Integer getPort() { return port; }
        public void setPort(Integer port) { this.port = port; }
        public double getWeight() { return weight; }
        public void setWeight(double weight) { this.weight = weight; }
    }
}
