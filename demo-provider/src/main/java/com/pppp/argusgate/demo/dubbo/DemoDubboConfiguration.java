package com.pppp.argusgate.demo.dubbo;

import com.pppp.argusgate.sdk.config.ArgusGateSdkProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/** Assembles the opt-in demo export lifecycle without Dubbo starter or registry integration. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "argusgate.demo.dubbo", name = "enabled", havingValue = "true")
@EnableConfigurationProperties({DemoDubboProperties.class, ArgusGateSdkProperties.class})
public class DemoDubboConfiguration {

    @Bean
    DemoDubboLifecycle demoDubboLifecycle(DemoDubboProperties properties,
                                         ArgusGateSdkProperties sdk,
                                         DemoEchoServiceImpl implementation,
                                         Environment environment) {
        properties.validate(sdk, environment.getProperty("argusgate.demo.http.service-name", "demo-provider"));
        return new DemoDubboLifecycle(new DemoDubboServiceExport(properties.getPort(), implementation));
    }
}
