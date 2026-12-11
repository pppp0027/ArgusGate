package com.pppp.argusgate.sdk.autoconfigure;

import com.pppp.argusgate.sdk.annotation.ArgusGateProtocol;
import com.pppp.argusgate.sdk.annotation.ArgusGateService;
import com.pppp.argusgate.sdk.lifecycle.SdkApplicationLifecycle;
import com.pppp.argusgate.sdk.registration.RegistrationClient;
import com.pppp.argusgate.sdk.registration.RegistrationClientFactory;
import com.pppp.argusgate.sdk.registration.ServiceRegistrar;
import com.pppp.argusgate.sdk.scan.AnnotatedEndpointScanner;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class ArgusGateSdkAutoConfigurationTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(ArgusGateSdkAutoConfiguration.class));

    @Test
    void disabledByDefaultDoesNotScanValidateOrCreateClient() {
        runner.withUserConfiguration(Endpoints.class).withPropertyValues("argusgate.sdk.nacos.password=")
                .run(context -> {
                    assertThat(context).hasNotFailed().doesNotHaveBean(ServiceRegistrar.class)
                            .doesNotHaveBean(AnnotatedEndpointScanner.class)
                            .doesNotHaveBean(RegistrationClientFactory.class);
                });
    }

    @Test
    void explicitlyDisabledIgnoresUnresolvedAnnotationAndInvalidCredentials() {
        runner.withUserConfiguration(UnresolvedEndpoint.class)
                .withPropertyValues("argusgate.sdk.enabled=false", "argusgate.sdk.nacos.server-addr=invalid")
                .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(ServiceRegistrar.class));
    }

    @Test
    void customRegistrarBacksOffEntireDefaultAssembly() {
        runner.withUserConfiguration(CustomRegistrar.class).withPropertyValues("argusgate.sdk.enabled=true")
                .run(context -> {
                    assertThat(context).hasNotFailed().hasSingleBean(ServiceRegistrar.class)
                            .doesNotHaveBean(AnnotatedEndpointScanner.class)
                            .doesNotHaveBean(RegistrationClientFactory.class)
                            .doesNotHaveBean(SdkApplicationLifecycle.class);
                });
    }

    @Test
    void pureDubboWorksWithoutWebLibrariesAndDoesNotRegisterBeforeReady() {
        RegistrationClient client = mock(RegistrationClient.class);
        RegistrationClientFactory factory = mock(RegistrationClientFactory.class);
        try {
            when(factory.create()).thenReturn(client);
        } catch (Exception impossible) {
            throw new AssertionError(impossible);
        }
        enabled().withUserConfiguration(Endpoints.class)
                .withClassLoader(new FilteredClassLoader("org.springframework.web", "org.apache.dubbo"))
                .withBean(RegistrationClientFactory.class, () -> factory).run(context -> {
                    assertThat(context).hasNotFailed();
                    verifyNoInteractions(factory, client);
                    var source = context.getSourceApplicationContext();
                    var ready = new ApplicationReadyEvent(new SpringApplication(), new String[0], source, Duration.ZERO);
                    source.publishEvent(ready);
                    source.publishEvent(ready);
                    verify(factory, times(1)).create();
                    verify(client, times(1)).register(argThat(endpoints -> endpoints.size() == 1
                            && endpoints.get(0).port() == 20880));
                    source.close();
                    verify(client, times(1)).deregister(anyList());
                    verify(client, times(1)).close();
                });
    }

    @Test
    void enabledWithoutEndpointsFailsBeforeClientCreation() {
        RegistrationClientFactory factory = mock(RegistrationClientFactory.class);
        enabled().withBean(RegistrationClientFactory.class, () -> factory).run(context -> {
            assertThat(context).hasFailed();
            verifyNoInteractions(factory);
        });
    }

    @Test
    void invalidConfigIsNotExcusedByBestEffort() {
        RegistrationClientFactory factory = mock(RegistrationClientFactory.class);
        enabled().withUserConfiguration(Endpoints.class).withBean(RegistrationClientFactory.class, () -> factory)
                .withPropertyValues("argusgate.sdk.fail-fast=false", "argusgate.sdk.registration.ip=host-name")
                .run(context -> {
                    assertThat(context).hasFailed();
                    verifyNoInteractions(factory);
                });
    }

    @Test
    void httpWithoutWebServerFailsAtReadyBeforeConnectingEvenWithBestEffort() {
        RegistrationClientFactory factory = mock(RegistrationClientFactory.class);
        enabled().withUserConfiguration(HttpEndpoint.class).withBean(RegistrationClientFactory.class, () -> factory)
                .withPropertyValues("argusgate.sdk.fail-fast=false").run(context -> {
                    assertThat(context).hasNotFailed();
                    var source = context.getSourceApplicationContext();
                    assertThatThrownBy(() -> source.publishEvent(new ApplicationReadyEvent(new SpringApplication(),
                            new String[0], source, Duration.ZERO))).isInstanceOf(IllegalArgumentException.class);
                    verifyNoInteractions(factory);
                });
    }

    private ApplicationContextRunner enabled() {
        return runner.withPropertyValues("argusgate.sdk.enabled=true", "argusgate.sdk.nacos.server-addr=localhost:8848",
                "argusgate.sdk.nacos.namespace=public", "argusgate.sdk.nacos.username=test",
                "argusgate.sdk.nacos.password=test-secret", "argusgate.sdk.registration.ip=127.0.0.1");
    }

    @Configuration(proxyBeanMethods = false)
    static class Endpoints {
        @Bean
        DubboEndpoint endpoint() { return new DubboEndpoint(); }
    }

    @ArgusGateService(service = "dubbo-service", protocol = ArgusGateProtocol.DUBBO, port = "20880")
    static class DubboEndpoint { }

    @Configuration(proxyBeanMethods = false)
    static class CustomRegistrar {
        @Bean
        ServiceRegistrar customRegistrar() { return mock(ServiceRegistrar.class); }
    }

    @Configuration(proxyBeanMethods = false)
    @ArgusGateService(service = "${THIS_MUST_NOT_BE_RESOLVED}")
    static class UnresolvedEndpoint { }

    @Configuration(proxyBeanMethods = false)
    @ArgusGateService(service = "http-service")
    static class HttpEndpoint { }
}
