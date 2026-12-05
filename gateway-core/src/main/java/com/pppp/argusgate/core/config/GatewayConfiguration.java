package com.pppp.argusgate.core.config;

import java.net.http.HttpClient;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pppp.argusgate.core.invoker.HttpForwardingService;
import com.pppp.argusgate.core.invoker.HttpHeaderPolicy;
import com.pppp.argusgate.core.invoker.HttpUpstreamInvoker;
import com.pppp.argusgate.core.route.RouteTable;
import com.pppp.argusgate.core.server.NettyHttpServer;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(GatewayProperties.class)
public class GatewayConfiguration {

    @Bean
    RouteTable routeTable(GatewayProperties properties) {
        return new RouteTable(properties.validatedRoutes());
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
    HttpForwardingService httpForwardingService(RouteTable routes, HttpUpstreamInvoker invoker) {
        return new HttpForwardingService(routes, invoker, new ObjectMapper());
    }

    @Bean
    NettyHttpServer nettyHttpServer(GatewayProperties properties, HttpForwardingService service) {
        return new NettyHttpServer(properties, service);
    }
}
