package com.pppp.argusgate.core.config;

import java.net.http.HttpClient;
import java.time.Clock;
import java.util.List;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pppp.argusgate.core.auth.ApiKeyFilter;
import com.pppp.argusgate.core.error.GatewayErrors;
import com.pppp.argusgate.core.filter.AccessLogFilter;
import com.pppp.argusgate.core.invoker.HttpHeaderPolicy;
import com.pppp.argusgate.core.invoker.HttpUpstreamInvoker;
import com.pppp.argusgate.core.request.GatewayRequestProcessor;
import com.pppp.argusgate.core.route.RouteFilter;
import com.pppp.argusgate.core.server.NettyHttpServer;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(GatewayProperties.class)
public class GatewayConfiguration {

    @Bean
    Clock authClock() {
        return Clock.systemUTC();
    }

    @Bean
    GatewayConfigStore gatewayConfigStore(GatewayProperties properties, Clock authClock) {
        properties.validateStartup();
        return new GatewayConfigStore(properties.toCandidate(), authClock);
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
    GatewayRequestProcessor gatewayRequestProcessor(GatewayConfigStore configStore, HttpUpstreamInvoker invoker) {
        return new GatewayRequestProcessor(configStore, List.of(new AccessLogFilter(), new RouteFilter(),
                new ApiKeyFilter()), invoker, new GatewayErrors(new ObjectMapper()));
    }

    @Bean
    NettyHttpServer nettyHttpServer(GatewayProperties properties, GatewayRequestProcessor processor) {
        return new NettyHttpServer(properties, processor);
    }
}
