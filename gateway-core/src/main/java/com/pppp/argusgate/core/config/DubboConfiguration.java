package com.pppp.argusgate.core.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pppp.argusgate.core.invoker.dubbo.DubboArgumentConverter;
import com.pppp.argusgate.core.invoker.dubbo.DubboCallExecutor;
import com.pppp.argusgate.core.invoker.dubbo.DubboReferenceCache;
import com.pppp.argusgate.core.invoker.dubbo.DubboReferenceLifecycle;
import com.pppp.argusgate.core.invoker.dubbo.DubboUpstreamInvoker;
import com.pppp.argusgate.core.lifecycle.DubboShutdownLifecycle;
import com.pppp.argusgate.core.registry.ServiceDirectory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Programmatic Dubbo adapter assembly, without registry discovery or Boot starter scanning. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "argusgate.dubbo", name = "enabled", havingValue = "true", matchIfMissing = true)
public class DubboConfiguration {
    @Bean(destroyMethod = "close")
    DubboCallExecutor dubboCallExecutor(DubboProperties properties) {
        properties.validate();
        return new DubboCallExecutor(properties);
    }
    @Bean(destroyMethod = "close")
    DubboReferenceCache dubboReferenceCache(DubboProperties properties) {
        return new DubboReferenceCache(properties.getMaxReferences(), properties.getConnectTimeout());
    }
    @Bean(destroyMethod = "close")
    DubboReferenceLifecycle dubboReferenceLifecycle(GatewayConfigStore store, ServiceDirectory directory,
                                                   DubboReferenceCache cache) {
        return new DubboReferenceLifecycle(store, directory, cache);
    }
    @Bean
    DubboUpstreamInvoker dubboUpstreamInvoker(DubboCallExecutor executor, DubboReferenceCache cache) {
        ObjectMapper mapper = new ObjectMapper();
        return new DubboUpstreamInvoker(new DubboArgumentConverter(mapper), executor, cache, mapper);
    }
    @Bean
    DubboShutdownLifecycle dubboShutdownLifecycle(DubboCallExecutor executor,
            DubboReferenceLifecycle references, DubboReferenceCache cache) {
        return new DubboShutdownLifecycle(executor, references, cache);
    }
}
