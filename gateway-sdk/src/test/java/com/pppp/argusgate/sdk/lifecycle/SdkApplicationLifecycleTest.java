package com.pppp.argusgate.sdk.lifecycle;

import com.pppp.argusgate.sdk.annotation.ArgusGateProtocol;
import com.pppp.argusgate.sdk.config.ArgusGateSdkProperties;
import com.pppp.argusgate.sdk.registration.DefaultServiceRegistrar;
import com.pppp.argusgate.sdk.registration.EndpointCompiler;
import com.pppp.argusgate.sdk.registration.EndpointDefinition;
import com.pppp.argusgate.sdk.registration.RegistrationClient;
import com.pppp.argusgate.sdk.registration.RegistrationClientFactory;
import com.pppp.argusgate.sdk.registration.ServiceRegistrar;
import com.pppp.argusgate.sdk.scan.AnnotatedEndpointScanner;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.event.ApplicationFailedEvent;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.web.context.WebServerApplicationContext;
import org.springframework.boot.web.context.WebServerGracefulShutdownLifecycle;
import org.springframework.boot.web.context.WebServerInitializedEvent;
import org.springframework.boot.web.server.WebServer;
import org.springframework.context.ConfigurableApplicationContext;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class SdkApplicationLifecycleTest {
    @Test
    void actualMainPortWinsAndSubcontextEventsAndReadinessAreIgnored() throws Exception {
        ConfigurableApplicationContext main = webContext();
        ConfigurableApplicationContext child = webContext();
        RegistrationClient client = mock(RegistrationClient.class);
        RegistrationClientFactory factory = mock(RegistrationClientFactory.class);
        when(factory.create()).thenReturn(client);
        SdkApplicationLifecycle lifecycle = lifecycle(main, new DefaultServiceRegistrar(factory, true), "");
        lifecycle.afterSingletonsInstantiated();
        lifecycle.start();
        lifecycle.onApplicationEvent(webEvent(main, 31415));
        lifecycle.onApplicationEvent(webEvent(child, 31416));
        lifecycle.onApplicationEvent(ready(child));
        verifyNoInteractions(client, factory);
        lifecycle.onApplicationEvent(ready(main));
        lifecycle.onApplicationEvent(ready(main));
        verify(factory, times(1)).create();
        verify(client).register(argThat(endpoints -> endpoints.size() == 1 && endpoints.get(0).port() == 31415));
        lifecycle.stop();
        lifecycle.onApplicationEvent(ready(main));
        lifecycle.destroy();
        verify(client, times(1)).close();
        assertThat(lifecycle.isRunning()).isFalse();
        assertThat(lifecycle.getPhase()).isGreaterThan(WebServerGracefulShutdownLifecycle.SMART_LIFECYCLE_PHASE);
    }

    @Test
    void explicitPortMismatchFailsBeforeClientCreation() {
        ConfigurableApplicationContext main = webContext();
        RegistrationClientFactory factory = mock(RegistrationClientFactory.class);
        SdkApplicationLifecycle lifecycle = lifecycle(main, new DefaultServiceRegistrar(factory, false), "8080");
        lifecycle.afterSingletonsInstantiated();
        lifecycle.start();
        lifecycle.onApplicationEvent(webEvent(main, 8081));
        assertThatThrownBy(() -> lifecycle.onApplicationEvent(ready(main)))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(factory);
        lifecycle.destroy();
    }

    @Test
    void failedStartupClosesRegistrarAndLateReadyCannotReviveIt() {
        ConfigurableApplicationContext main = webContext();
        RegistrationClientFactory factory = mock(RegistrationClientFactory.class);
        SdkApplicationLifecycle lifecycle = lifecycle(main, new DefaultServiceRegistrar(factory, true), "");
        lifecycle.afterSingletonsInstantiated();
        lifecycle.start();
        lifecycle.onApplicationEvent(new ApplicationFailedEvent(new SpringApplication(), new String[0], main,
                new IllegalStateException("startup failed")));
        lifecycle.onApplicationEvent(ready(main));
        lifecycle.destroy();
        verifyNoInteractions(factory);
    }

    @Test
    void eachStopCallbackWaitsForCleanupAndOneThrowingCallbackDoesNotSuppressAnother() {
        ConfigurableApplicationContext main = webContext();
        ServiceRegistrar registrar = mock(ServiceRegistrar.class);
        CompletableFuture<Void> cleanup = new CompletableFuture<>();
        when(registrar.closeAsync()).thenReturn(cleanup);
        SdkApplicationLifecycle lifecycle = lifecycle(main, registrar, "");
        lifecycle.start();
        AtomicInteger first = new AtomicInteger();
        AtomicInteger second = new AtomicInteger();
        lifecycle.stop(() -> {
            first.incrementAndGet();
            throw new IllegalStateException("caller callback failed");
        });
        lifecycle.stop(second::incrementAndGet);
        assertThat(first).hasValue(0);
        assertThat(second).hasValue(0);
        assertThat(lifecycle.isRunning()).isTrue();
        cleanup.complete(null);
        assertThat(first).hasValue(1);
        assertThat(second).hasValue(1);
        assertThat(lifecycle.isRunning()).isFalse();
        lifecycle.onApplicationEvent(ready(main));
        verify(registrar, never()).register(anyList());
    }

    private static SdkApplicationLifecycle lifecycle(ConfigurableApplicationContext context,
                                                      ServiceRegistrar registrar, String port) {
        ArgusGateSdkProperties properties = new ArgusGateSdkProperties();
        properties.getNacos().setServerAddr("localhost:8848");
        properties.getNacos().setNamespace("public");
        properties.getNacos().setUsername("test");
        properties.getNacos().setPassword("test-secret");
        properties.getRegistration().setIp("127.0.0.1");
        AnnotatedEndpointScanner scanner = mock(AnnotatedEndpointScanner.class);
        when(scanner.scan()).thenReturn(List.of(new EndpointDefinition("http-service", ArgusGateProtocol.HTTP,
                "", port, "", "", List.of())));
        return new SdkApplicationLifecycle(context, properties, scanner, new EndpointCompiler(), registrar);
    }

    private static ConfigurableApplicationContext webContext() {
        return mock(ConfigurableApplicationContext.class, withSettings().extraInterfaces(WebServerApplicationContext.class));
    }

    private static WebServerInitializedEvent webEvent(ConfigurableApplicationContext context, int port) {
        WebServer server = mock(WebServer.class);
        when(server.getPort()).thenReturn(port);
        return new WebServerInitializedEvent(server) {
            @Override
            public WebServerApplicationContext getApplicationContext() {
                return (WebServerApplicationContext) context;
            }
        };
    }

    private static ApplicationReadyEvent ready(ConfigurableApplicationContext context) {
        return new ApplicationReadyEvent(new SpringApplication(), new String[0], context, Duration.ZERO);
    }
}
