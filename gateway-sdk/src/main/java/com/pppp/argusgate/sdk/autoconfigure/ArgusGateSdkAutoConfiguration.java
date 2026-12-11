package com.pppp.argusgate.sdk.autoconfigure;

import com.pppp.argusgate.sdk.config.ArgusGateSdkProperties;
import com.pppp.argusgate.sdk.lifecycle.SdkApplicationLifecycle;
import com.pppp.argusgate.sdk.nacos.NacosRegistrationClientFactory;
import com.pppp.argusgate.sdk.registration.DefaultServiceRegistrar;
import com.pppp.argusgate.sdk.registration.EndpointCompiler;
import com.pppp.argusgate.sdk.registration.RegistrationClientFactory;
import com.pppp.argusgate.sdk.registration.ServiceRegistrar;
import com.pppp.argusgate.sdk.scan.AnnotatedEndpointScanner;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

/** Selects the default SDK implementation only when explicitly enabled and not replaced by the application. */
@AutoConfiguration
@ConditionalOnProperty(prefix = "argusgate.sdk", name = "enabled", havingValue = "true")
@ConditionalOnMissingBean(ServiceRegistrar.class)
@EnableConfigurationProperties(ArgusGateSdkProperties.class)
public class ArgusGateSdkAutoConfiguration {
    @Bean
    @ConditionalOnMissingBean(RegistrationClientFactory.class)
    RegistrationClientFactory argusGateRegistrationClientFactory(ArgusGateSdkProperties properties) {
        return new NacosRegistrationClientFactory(properties);
    }

    @Bean(destroyMethod = "")
    ServiceRegistrar argusGateServiceRegistrar(RegistrationClientFactory factory,
                                             ArgusGateSdkProperties properties) {
        return new DefaultServiceRegistrar(factory, properties.isFailFast());
    }

    @Bean
    AnnotatedEndpointScanner argusGateEndpointScanner(ConfigurableApplicationContext context,
                                                     Environment environment) {
        return new AnnotatedEndpointScanner(context.getBeanFactory(), environment);
    }

    @Bean
    EndpointCompiler argusGateEndpointCompiler() {
        return new EndpointCompiler();
    }

    @Bean
    SdkApplicationLifecycle argusGateSdkLifecycle(ConfigurableApplicationContext context,
                                                ArgusGateSdkProperties properties,
                                                AnnotatedEndpointScanner scanner,
                                                EndpointCompiler compiler,
                                                ServiceRegistrar registrar) {
        return new SdkApplicationLifecycle(context, properties, scanner, compiler, registrar);
    }
}
