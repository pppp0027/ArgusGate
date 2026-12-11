package com.pppp.argusgate.center.config;

import java.time.Clock;

import com.alibaba.nacos.api.NacosFactory;
import com.pppp.argusgate.center.publication.RemoteConfigPort;
import com.pppp.argusgate.center.publication.nacos.NacosRemoteConfigPort;
import com.pppp.argusgate.model.config.GatewayConfigJsonCodec;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Selects adapters and assembles dependencies; no publication protocol lives here. */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(CenterProperties.class)
public class CenterConfiguration {

    @Bean
    Clock centerClock() {
        return Clock.systemUTC();
    }

    @Bean
    GatewayConfigJsonCodec gatewayConfigJsonCodec() {
        return new GatewayConfigJsonCodec();
    }

    @Bean
    TransactionTemplate centerTransactions(PlatformTransactionManager transactionManager) {
        return new TransactionTemplate(transactionManager);
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(RemoteConfigPort.class)
    @ConditionalOnProperty(prefix = "argusgate.center.nacos", name = "enabled",
            havingValue = "true", matchIfMissing = true)
    RemoteConfigPort nacosRemoteConfigPort(CenterProperties properties) {
        CenterProperties.Nacos nacos = properties.getNacos();
        try {
            return new NacosRemoteConfigPort(NacosFactory.createConfigService(nacos.clientProperties()),
                    nacos.getDataId(), nacos.getGroup(), nacos.getTimeout());
        } catch (Exception exception) {
            throw new IllegalStateException("Nacos configuration client creation failed");
        }
    }
}
