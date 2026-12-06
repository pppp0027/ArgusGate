package com.pppp.argusgate.core.config;

import java.net.http.HttpClient;
import java.time.Clock;
import java.util.List;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pppp.argusgate.core.auth.ApiKeyFilter;
import com.pppp.argusgate.core.error.GatewayErrors;
import com.pppp.argusgate.core.filter.AccessLogFilter;
import com.pppp.argusgate.core.invoker.HttpHeaderPolicy;
import com.pppp.argusgate.core.config.nacos.NacosConfigSource;
import com.pppp.argusgate.core.config.nacos.NacosGatewayConfiguration;
import com.pppp.argusgate.core.invoker.HttpUpstreamInvoker;
import com.pppp.argusgate.core.invoker.UpstreamTargetResolver;
import com.pppp.argusgate.core.ratelimit.RateLimitChecker;
import com.pppp.argusgate.core.ratelimit.RateLimitFilter;
import com.pppp.argusgate.core.ratelimit.redis.RedisRateLimitConfiguration;
import com.pppp.argusgate.core.registry.ServiceDirectory;
import com.pppp.argusgate.core.request.GatewayRequestProcessor;
import com.pppp.argusgate.core.route.RouteFilter;
import com.pppp.argusgate.core.server.NettyHttpServer;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(GatewayProperties.class)
@Import({NacosGatewayConfiguration.class, RedisRateLimitConfiguration.class})
public class GatewayConfiguration {

    @Bean
    Clock authClock() {
        return Clock.systemUTC();
    }

    @Bean
    ServiceDirectory serviceDirectory() {
        return new ServiceDirectory();
    }

    @Bean
    GatewayConfigStore gatewayConfigStore(GatewayProperties properties, Clock authClock,
                                          ObjectProvider<NacosConfigSource> nacosSource) {
        properties.validateStartup();
        boolean rateLimitEnabled = properties.getRedis().isEnabled();
        NacosConfigSource source = nacosSource.getIfAvailable();
        if (source != null) {
            return source.bootstrap(authClock, rateLimitEnabled);
        }
        return new GatewayConfigStore(properties.toCandidate(), authClock,
                new GatewayConfigCapabilities(false, rateLimitEnabled), null);
    }

    @Bean
    HttpUpstreamInvoker httpUpstreamInvoker(GatewayProperties properties) {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(properties.getUpstream().getConnectTimeout())
                .version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        return new HttpUpstreamInvoker(client, properties.getUpstream().getResponseTimeout(), new HttpHeaderPolicy());
    }

    @Bean
    GatewayRequestProcessor gatewayRequestProcessor(GatewayProperties properties, GatewayConfigStore configStore,
                                                    HttpUpstreamInvoker invoker, ServiceDirectory directory,
                                                    RateLimitChecker rateLimitChecker) {
        return new GatewayRequestProcessor(configStore, List.of(new AccessLogFilter(), new RouteFilter(),
                new ApiKeyFilter(), new RateLimitFilter(rateLimitChecker, properties.getRedis().isEnabled(),
                        properties.getRedis().resolveFailureMode())), invoker, new GatewayErrors(new ObjectMapper()),
                new UpstreamTargetResolver(directory));
    }

    @Bean
    NettyHttpServer nettyHttpServer(GatewayProperties properties, GatewayRequestProcessor processor) {
        return new NettyHttpServer(properties, processor);
    }
}
