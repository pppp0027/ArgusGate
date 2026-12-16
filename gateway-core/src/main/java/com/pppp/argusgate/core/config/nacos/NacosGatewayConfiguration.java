package com.pppp.argusgate.core.config.nacos;

import java.time.Clock;

import com.alibaba.nacos.api.NacosFactory;
import com.pppp.argusgate.model.config.GatewayConfigJsonCodec;
import com.pppp.argusgate.core.config.GatewayConfigStore;
import com.pppp.argusgate.core.dependency.DependencyStateRegistry;
import com.pppp.argusgate.core.registry.DiscoveryRetryPolicy;
import com.pppp.argusgate.core.registry.ServiceDirectory;
import com.pppp.argusgate.core.registry.ServiceDiscoveryClient;
import com.pppp.argusgate.core.registry.ServiceSubscriptionCoordinator;
import com.pppp.argusgate.core.registry.nacos.NacosServiceDiscoveryClient;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "argusgate.nacos", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(NacosProperties.class)
public class NacosGatewayConfiguration {
    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(NacosConfigClient.class)
    NacosConfigClient nacosConfigClient(NacosProperties properties) {
        properties.validate();
        try {
            return new NacosConfigClientAdapter(NacosFactory.createConfigService(properties.clientProperties()),
                    properties.getConfig().getDataId(), properties.getConfig().getGroup(), properties.getConfig().getTimeout());
        } catch (Exception exception) {
            throw new IllegalStateException("Nacos configuration client creation failed");
        }
    }

    @Bean(destroyMethod = "close")
    NacosConfigSource nacosConfigSource(NacosConfigClient client, NacosProperties properties) {
        properties.validate();
        return new NacosConfigSource(client, new GatewayConfigJsonCodec());
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(ServiceDiscoveryClient.class)
    ServiceDiscoveryClient serviceDiscoveryClient(NacosProperties properties) {
        properties.validate();
        try {
            return new NacosServiceDiscoveryClient(NacosFactory.createNamingService(properties.clientProperties()),
                    properties.getDiscovery().getGroup());
        } catch (Exception exception) {
            throw new IllegalStateException("Nacos discovery client creation failed");
        }
    }

    @Bean(destroyMethod = "close")
    ServiceSubscriptionCoordinator serviceSubscriptions(ServiceDirectory directory, ServiceDiscoveryClient client,
                                                       NacosProperties properties, Clock authClock,
                                                       DependencyStateRegistry dependencies) {
        var discovery = properties.getDiscovery();
        return new ServiceSubscriptionCoordinator(directory, client, new DiscoveryRetryPolicy(
                discovery.getInitialRetryDelay(), discovery.getMaxRetryDelay(), discovery.getJitter()), authClock,
                dependencies, discovery.getReconcileInterval());
    }

    @Bean(destroyMethod = "close")
    NacosGatewayRuntime nacosGatewayRuntime(NacosConfigSource source, GatewayConfigStore store,
                                          ServiceSubscriptionCoordinator subscriptions,
                                          DependencyStateRegistry dependencies) {
        return new NacosGatewayRuntime(source, store, subscriptions, dependencies);
    }
}
