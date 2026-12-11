package com.pppp.argusgate.center.config;

import com.pppp.argusgate.center.publication.RemoteConfigPort;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/** Fails startup when required secrets or the remote port are missing. */
@Component
public class CenterStartupCheck implements InitializingBean {

    private final CenterProperties properties;
    private final Environment environment;
    private final RemoteConfigPort remote;

    public CenterStartupCheck(CenterProperties properties, Environment environment, RemoteConfigPort remote) {
        this.properties = properties;
        this.environment = environment;
        this.remote = remote;
    }

    @Override
    public void afterPropertiesSet() {
        properties.validate();
        require("spring.datasource.url", "database URL");
        require("spring.datasource.username", "database username");
        require("spring.datasource.password", "database password");
    }

    private void require(String key, String description) {
        String value = environment.getProperty(key);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("ArgusGate Center requires a nonblank " + description);
        }
    }
}
