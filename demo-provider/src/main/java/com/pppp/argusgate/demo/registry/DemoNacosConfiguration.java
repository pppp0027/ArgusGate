package com.pppp.argusgate.demo.registry;

import com.alibaba.nacos.api.NacosFactory;
import com.alibaba.nacos.api.exception.NacosException;
import com.alibaba.nacos.api.naming.NamingService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Properties;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "argusgate.nacos", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(DemoNacosProperties.class)
public class DemoNacosConfiguration {

    @Bean
    @ConditionalOnMissingBean(NamingServiceFactory.class)
    NamingServiceFactory demoNamingServiceFactory() {
        return NacosFactory::createNamingService;
    }

    @Bean
    DemoNacosRegistration demoNacosRegistration(DemoNacosProperties properties,
                                                NamingServiceFactory factory,
                                                ConfigurableApplicationContext context) {
        return new DemoNacosRegistration(properties, factory, context);
    }

    /** Isolates SDK creation so registration tests never contact a real server. */
    @FunctionalInterface
    public interface NamingServiceFactory {
        NamingService create(Properties properties) throws NacosException;
    }
}
