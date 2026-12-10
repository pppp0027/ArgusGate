package com.pppp.argusgate.core.lifecycle;

import java.net.URI;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import com.pppp.argusgate.core.config.GatewayConfigStore;
import com.pppp.argusgate.core.config.GatewayProperties;
import com.pppp.argusgate.core.config.nacos.NacosConfigSource;
import com.pppp.argusgate.core.config.nacos.NacosGatewayRuntime;
import com.pppp.argusgate.core.dependency.DependencyStateRegistry;
import com.pppp.argusgate.core.invoker.dubbo.*;
import com.pppp.argusgate.core.ratelimit.redis.*;
import com.pppp.argusgate.core.registry.ServiceSubscriptionCoordinator;
import com.pppp.argusgate.core.request.GatewayRequestProcessor;
import com.pppp.argusgate.core.server.NettyHttpServer;
import com.pppp.argusgate.model.config.GatewayConfigCandidate;
import com.pppp.argusgate.model.route.AuthPolicy;
import com.pppp.argusgate.model.route.Route;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class GatewayShutdownOrderTest {
    @Test
    void springStopsRpcAndDependenciesBetweenListenerDrainAndTransportRelease() {
        List<String> closed = new ArrayList<>();
        GatewayProperties properties = new GatewayProperties();
        properties.getServer().setPort(0);
        GatewayLifecycleState state = new GatewayLifecycleState();
        NettyHttpServer server = spy(new NettyHttpServer(properties, mock(GatewayRequestProcessor.class),
                new InFlightRequests(), state, true));
        doAnswer(call -> {
            boolean wasRunning = server.isRunning();
            call.callRealMethod();
            if (wasRunning) { closed.add("drain"); }
            return null;
        }).when(server).stop();
        doAnswer(call -> { closed.add("netty"); return call.callRealMethod(); }).when(server).releaseTransport();
        DubboCallExecutor executor = mock(DubboCallExecutor.class);
        DubboReferenceLifecycle references = mock(DubboReferenceLifecycle.class);
        DubboReferenceCache cache = mock(DubboReferenceCache.class);
        doAnswer(call -> { closed.add("rpc-tasks"); return null; }).when(executor).close();
        doAnswer(call -> { closed.add("rpc-listeners"); return null; }).when(references).close();
        doAnswer(call -> { closed.add("rpc-references"); return null; }).when(cache).close();
        NacosConfigSource source = mock(NacosConfigSource.class);
        ServiceSubscriptionCoordinator subscriptions = mock(ServiceSubscriptionCoordinator.class);
        doAnswer(call -> { closed.add("nacos"); return null; }).when(source).close();
        Route route = new Route("test", "/test", Set.of("GET"), URI.create("http://localhost"), 0, AuthPolicy.NONE);
        GatewayConfigStore store = new GatewayConfigStore(new GatewayConfigCandidate(List.of(route), List.of()), Clock.systemUTC());
        NacosGatewayRuntime nacos = new NacosGatewayRuntime(source, store, subscriptions, new DependencyStateRegistry());
        RedisScriptExecutor redisClient = mock(RedisScriptExecutor.class);
        RedisTokenBucketRateLimiter limiter = mock(RedisTokenBucketRateLimiter.class);
        doAnswer(call -> { closed.add("redis"); return null; }).when(redisClient).close();
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean("nettyHttpServer", NettyHttpServer.class, () -> server);
            context.registerBean("lastTransport", GatewayShutdownLifecycle.class,
                    () -> new GatewayShutdownLifecycle(() -> context.getBean(NettyHttpServer.class)));
            context.registerBean("dubboShutdown", DubboShutdownLifecycle.class,
                    () -> new DubboShutdownLifecycle(executor, references, cache));
            context.registerBean("nacosRuntime", NacosGatewayRuntime.class, () -> nacos);
            context.registerBean("redisRuntime", RedisRateLimitRuntime.class,
                    () -> new RedisRateLimitRuntime(redisClient, limiter));
            context.refresh();
            assertThat(server.port()).isPositive();
            context.stop();
            assertThat(closed).containsExactly("drain", "rpc-tasks", "rpc-listeners", "rpc-references",
                    "nacos", "redis", "netty");
            assertThat(state.phase()).isEqualTo(GatewayLifecycleState.Phase.STOPPED);
            assertThat(server.port()).isEqualTo(-1);
            context.stop();
            assertThat(closed).hasSize(7);
        } finally {
            server.releaseTransport();
            nacos.close();
        }
    }
}
