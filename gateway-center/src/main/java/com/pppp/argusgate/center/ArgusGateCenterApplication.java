package com.pppp.argusgate.center;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class ArgusGateCenterApplication {

    static final String NACOS_DEFAULT_LOGGING_PROPERTY = "nacos.logging.default.config.enabled";

    public static void main(String[] args) {
        // Keep Nacos logs on the application console instead of its default files under user.home.
        System.setProperty(NACOS_DEFAULT_LOGGING_PROPERTY, "false");
        SpringApplication.run(ArgusGateCenterApplication.class, args);
    }
}
