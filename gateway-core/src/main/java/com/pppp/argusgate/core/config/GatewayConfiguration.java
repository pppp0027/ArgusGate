package com.pppp.argusgate.core.config;

import java.net.http.HttpClient;
import java.time.Clock;
import java.util.List;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pppp.argusgate.core.auth.ApiKeyFilter;
import com.pppp.argusgate.core.error.GatewayErrors;
import com.pppp.argusgate.core.filter.AccessLogFilter;
import com.pppp.argusgate.core.gray.GrayRoutingFilter;
import com.pppp.argusgate.core.invoker.HttpHeaderPolicy;
import com.pppp.argusgate.core.config.nacos.NacosConfigSource;
import com.pppp.argusgate.core.config.nacos.NacosGatewayConfiguration;
import com.pppp.argusgate.core.config.nacos.NacosProperties;
import com.pppp.argusgate.core.dependency.Dependency;
import com.pppp.argusgate.core.dependency.DependencyStateRegistry;
import com.pppp.argusgate.core.invoker.HttpUpstreamInvoker;
import com.pppp.argusgate.core.invoker.ResilientUpstreamExecutor;
import com.pppp.argusgate.core.invoker.UpstreamTargetResolver;
import com.pppp.argusgate.core.lifecycle.GatewayLifecycleState;
import com.pppp.argusgate.core.lifecycle.InFlightRequests;
import com.pppp.argusgate.core.llm.LlmExecutor;
import com.pppp.argusgate.core.llm.ProviderRegistry;
import com.pppp.argusgate.core.management.AccessLogBuffer;
import com.pppp.argusgate.core.management.ManagementConfiguration;
import com.pppp.argusgate.core.observability.GatewayMetrics;
import com.pppp.argusgate.core.ratelimit.RateLimitChecker;
import com.pppp.argusgate.core.ratelimit.RateLimitFilter;
import com.pppp.argusgate.core.ratelimit.redis.RedisRateLimitConfiguration;
import com.pppp.argusgate.core.registry.ServiceDirectory;
import com.pppp.argusgate.core.request.GatewayRequestProcessor;
import com.pppp.argusgate.core.resilience.BackoffCalculator;
import com.pppp.argusgate.core.resilience.CircuitBreakerRegistry;
import com.pppp.argusgate.core.resilience.ExecutorDelayScheduler;
import com.pppp.argusgate.core.route.RouteFilter;
import com.pppp.argusgate.core.server.NettyHttpServer;
import com.pppp.argusgate.model.config.GatewayConfigCapabilities;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.ConfigurableEnvironment;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({GatewayProperties.class, DubboProperties.class, ProviderRegistry.class})
@Import({NacosGatewayConfiguration.class, RedisRateLimitConfiguration.class, ManagementConfiguration.class,
        DubboConfiguration.class, LlmConfiguration.class})
public class GatewayConfiguration {

    /**
     * Single authoritative route-config validation hook. Runs during BeanFactory post-processing,
     * after ConfigData and test/initializer property overrides are installed and before
     * ConfigurationPropertiesBindingPostProcessor binds GatewayProperties.
     */
    @Bean
    static BeanFactoryPostProcessor gatewayRouteConfigValidator() {
        return beanFactory -> {
            Object environment = beanFactory.getBean(ConfigurableApplicationContext.ENVIRONMENT_BEAN_NAME);
            if (environment instanceof ConfigurableEnvironment configurableEnvironment) {
                GatewayRouteYamlValidator.validate(configurableEnvironment);
            }
        };
    }

    @Bean
    Clock authClock() {
        return Clock.systemUTC();
    }

    @Bean
    InFlightRequests inFlightRequests() {
        return new InFlightRequests();
    }

    @Bean
    GatewayLifecycleState gatewayLifecycleState() {
        return new GatewayLifecycleState();
    }

    @Bean
    DependencyStateRegistry dependencyStateRegistry(GatewayProperties properties,
                                                    ObjectProvider<NacosProperties> nacosProperties) {
        DependencyStateRegistry registry = new DependencyStateRegistry();
        boolean nacosEnabled = nacosProperties.getIfAvailable() != null;
        registry.configure(Dependency.NACOS_CONFIG, nacosEnabled);
        registry.configure(Dependency.NACOS_DISCOVERY, nacosEnabled);
        registry.configure(Dependency.REDIS, properties.getRedis().isEnabled());
        return registry;
    }

    @Bean
    ServiceDirectory serviceDirectory(GatewayProperties properties, Clock authClock) {
        return new ServiceDirectory(properties.toInstanceHealthSettings(), authClock);
    }

    @Bean
    CircuitBreakerRegistry circuitBreakerRegistry(GatewayConfigStore configStore) {
        CircuitBreakerRegistry registry = new CircuitBreakerRegistry();
        configStore.onReconcile(registry::reconcile);
        return registry;
    }

    @Bean(destroyMethod = "close")
    ExecutorDelayScheduler retryDelayScheduler() {
        return new ExecutorDelayScheduler();
    }

    @Bean
    UpstreamTargetResolver upstreamTargetResolver(ServiceDirectory directory) {
        return new UpstreamTargetResolver(directory);
    }

    @Bean
    ResilientUpstreamExecutor resilientUpstreamExecutor(com.pppp.argusgate.core.invoker.UpstreamInvoker invoker,
                                                         UpstreamTargetResolver resolver,
                                                         ServiceDirectory directory,
                                                         CircuitBreakerRegistry circuits,
                                                         ExecutorDelayScheduler delays,
                                                         GatewayProperties properties,
                                                         Clock authClock,
                                                         GatewayMetrics metrics) {
        return new ResilientUpstreamExecutor(invoker, resolver, directory, circuits, delays,
                properties.getUpstream().getResponseTimeout(), authClock,
                System::nanoTime, new BackoffCalculator(() -> java.util.concurrent.ThreadLocalRandom.current().nextDouble()),
                metrics);
    }

    @Bean
    GatewayConfigStore gatewayConfigStore(GatewayProperties properties, Clock authClock,
                                          ObjectProvider<NacosConfigSource> nacosSource, DubboProperties dubbo,
                                          ProviderRegistry providers) {
        properties.validateStartup();
        dubbo.validate();
        boolean rateLimitEnabled = properties.getRedis().isEnabled();
        NacosConfigSource source = nacosSource.getIfAvailable();
        var capabilities = new GatewayConfigCapabilities(source != null, rateLimitEnabled, dubbo.isEnabled(),
                providers.enabled(), providers.ids());
        if (source != null) {
            return source.bootstrap(authClock, capabilities);
        }
        return new GatewayConfigStore(properties.toCandidate(), authClock, capabilities, null);
    }

    @Bean
    HttpUpstreamInvoker httpUpstreamInvoker(GatewayProperties properties) {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(properties.getUpstream().getConnectTimeout())
                .version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        return new HttpUpstreamInvoker(client, properties.getUpstream().getResponseTimeout(),
                new HttpHeaderPolicy(), properties.getUpstream().getSseIdleTimeout());
    }

    @Bean
    @org.springframework.context.annotation.Primary
    com.pppp.argusgate.core.invoker.UpstreamInvoker upstreamInvoker(HttpUpstreamInvoker http,
            ObjectProvider<com.pppp.argusgate.core.invoker.dubbo.DubboUpstreamInvoker> dubbo) {
        return com.pppp.argusgate.core.invoker.UpstreamInvoker.routing(
                com.pppp.argusgate.core.invoker.UpstreamInvoker.http(http), dubbo.getIfAvailable());
    }

    @Bean
    com.pppp.argusgate.core.lifecycle.GatewayShutdownLifecycle gatewayShutdownLifecycle(
            ObjectProvider<NettyHttpServer> server) {
        return new com.pppp.argusgate.core.lifecycle.GatewayShutdownLifecycle(server::getObject);
    }

    @Bean
    GatewayRequestProcessor gatewayRequestProcessor(GatewayProperties properties, GatewayConfigStore configStore,
                                                    ResilientUpstreamExecutor executor,
                                                    ObjectProvider<LlmExecutor> llm,
                                                    RateLimitChecker rateLimitChecker,
                                                    InFlightRequests inFlight,
                                                    GatewayMetrics metrics,
                                                    AccessLogBuffer accessLogBuffer) {
        return new GatewayRequestProcessor(configStore, List.of(new AccessLogFilter(accessLogBuffer), new RouteFilter(),
                new ApiKeyFilter(), new RateLimitFilter(rateLimitChecker, properties.getRedis().isEnabled(),
                        properties.getRedis().resolveFailureMode(), metrics),
                new GrayRoutingFilter(metrics)), context -> context.llmRoute()
                        ? llm.getObject().execute(context) : executor.execute(context),
                new GatewayErrors(new ObjectMapper()), inFlight, metrics);
    }

    @Bean
    NettyHttpServer nettyHttpServer(GatewayProperties properties, GatewayRequestProcessor processor,
                                    InFlightRequests inFlight, GatewayLifecycleState lifecycle) {
        return new NettyHttpServer(properties, processor, inFlight, lifecycle, true);
    }
}
