package com.pppp.argusgate.sdk.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.LinkedHashMap;
import java.util.Map;

/** Holds SDK input configuration; validation is performed separately. */
@ConfigurationProperties("argusgate.sdk")
public class ArgusGateSdkProperties {
    private boolean enabled;
    private boolean failFast = true;
    private Nacos nacos = new Nacos();
    private Registration registration = new Registration();

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public boolean isFailFast() { return failFast; }
    public void setFailFast(boolean failFast) { this.failFast = failFast; }
    public Nacos getNacos() { return nacos; }
    public void setNacos(Nacos nacos) { this.nacos = nacos; }
    public Registration getRegistration() { return registration; }
    public void setRegistration(Registration registration) { this.registration = registration; }

    public static class Nacos {
        private String serverAddr = "127.0.0.1:8848";
        private String namespace = "public";
        private String username;
        private String password;

        public String getServerAddr() { return serverAddr; }
        public void setServerAddr(String serverAddr) { this.serverAddr = serverAddr; }
        public String getNamespace() { return namespace; }
        public void setNamespace(String namespace) { this.namespace = namespace; }
        public String getUsername() { return username; }
        public void setUsername(String username) { this.username = username; }
        public String getPassword() { return password; }
        public void setPassword(String password) { this.password = password; }
    }

    public static class Registration {
        private String group = "DEFAULT_GROUP";
        private String ip;
        private double weight = 1.0;
        private Map<String, String> metadata = new LinkedHashMap<>();

        public String getGroup() { return group; }
        public void setGroup(String group) { this.group = group; }
        public String getIp() { return ip; }
        public void setIp(String ip) { this.ip = ip; }
        public double getWeight() { return weight; }
        public void setWeight(double weight) { this.weight = weight; }
        public Map<String, String> getMetadata() { return metadata; }
        public void setMetadata(Map<String, String> metadata) { this.metadata = metadata; }
    }
}
