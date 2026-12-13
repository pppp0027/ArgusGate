package com.pppp.argusgate.core.config;

import java.time.Clock;
import java.util.concurrent.ScheduledThreadPoolExecutor;

import com.pppp.argusgate.core.llm.LlmExecutor;
import com.pppp.argusgate.core.llm.LlmMetrics;
import com.pppp.argusgate.core.llm.ProviderRegistry;
import com.pppp.argusgate.core.llm.quota.RedisTokenQuota;
import com.pppp.argusgate.core.llm.quota.TokenQuota;
import com.pppp.argusgate.core.llm.transport.ProviderClient;
import com.pppp.argusgate.core.observability.micrometer.LlmMetricsRecorder;
import com.pppp.argusgate.core.ratelimit.redis.RedisScriptExecutor;
import com.pppp.argusgate.core.resilience.CircuitBreakerRegistry;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "argusgate.llm", name = "enabled", havingValue = "true")
public class LlmConfiguration {
    @Bean(destroyMethod = "shutdownNow")
    ScheduledThreadPoolExecutor llmTimers() {
        var timers = new ScheduledThreadPoolExecutor(2);
        timers.setRemoveOnCancelPolicy(true);
        return timers;
    }

    @Bean(destroyMethod = "close")
    ProviderClient providerClient(ScheduledThreadPoolExecutor llmTimers) {
        return new ProviderClient(llmTimers);
    }

    @Bean
    TokenQuota tokenQuota(RedisScriptExecutor redis, Clock clock) {
        return new RedisTokenQuota(redis, clock);
    }

    @Bean(destroyMethod = "close")
    LlmMetricsRecorder llmMetrics(GatewayConfigStore store, ObjectProvider<MeterRegistry> registry) {
        return new LlmMetricsRecorder(store, registry.getIfAvailable());
    }

    @Bean
    LlmExecutor llmExecutor(ProviderRegistry providers, ProviderClient client, TokenQuota quota,
                            CircuitBreakerRegistry circuits, ScheduledThreadPoolExecutor llmTimers,
                            Clock clock, LlmMetrics metrics) {
        return new LlmExecutor(providers, client, quota, circuits, llmTimers, clock, metrics);
    }
}
