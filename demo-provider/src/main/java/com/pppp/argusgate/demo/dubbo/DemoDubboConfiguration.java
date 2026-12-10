package com.pppp.argusgate.demo.dubbo;

import com.pppp.argusgate.demo.registry.DemoNacosConfiguration.NamingServiceFactory;
import com.pppp.argusgate.demo.registry.DemoNacosProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Assembles the opt-in demo export lifecycle without Dubbo starter or registry integration. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "argusgate.demo.dubbo", name = "enabled", havingValue = "true")
@EnableConfigurationProperties({DemoDubboProperties.class, DemoNacosProperties.class})
public class DemoDubboConfiguration {

    @Bean
    DemoDubboLifecycle demoDubboLifecycle(DemoDubboProperties properties,
                                         DemoNacosProperties nacos,
                                         NamingServiceFactory factory) {
        properties.validate(nacos);
        return new DemoDubboLifecycle(new DemoDubboServiceExport(properties.getPort()),
                new DemoDubboRegistration(nacos, factory, properties.getServiceName()));
    }
}
