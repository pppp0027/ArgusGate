package com.pppp.argusgate.demo.registry;

import com.alibaba.nacos.api.exception.NacosException;
import com.alibaba.nacos.api.naming.NamingService;
import com.alibaba.nacos.api.naming.pojo.Instance;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServer;
import org.springframework.boot.web.servlet.context.AnnotationConfigServletWebServerApplicationContext;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.boot.web.servlet.context.ServletWebServerInitializedEvent;
import org.springframework.core.env.MapPropertySource;

import java.util.Map;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class DemoNacosRegistrationTest {

    private final NamingService client = mock(NamingService.class);
    private final DemoNacosConfiguration.NamingServiceFactory factory =
            mock(DemoNacosConfiguration.NamingServiceFactory.class);
    private final ServletWebServerApplicationContext context = mock(ServletWebServerApplicationContext.class);

    @Test
    void disabledConfigurationDoesNotCreateRegistrationOrFactory() {
        new ApplicationContextRunner().withUserConfiguration(DemoNacosConfiguration.class)
                .run(application -> {
                    assertThat(application).hasNotFailed();
                    assertThat(application).doesNotHaveBean(DemoNacosRegistration.class);
                    assertThat(application).doesNotHaveBean(DemoNacosConfiguration.NamingServiceFactory.class);
                    assertThat(application).doesNotHaveBean(NamingService.class);
                });
    }

    @Test
    void enabledConfigurationFailsBeforeClientCreationWhenCredentialsAreMissing() {
        new ApplicationContextRunner().withUserConfiguration(DemoNacosConfiguration.class)
                .withBean(DemoNacosConfiguration.NamingServiceFactory.class, () -> factory)
                .withPropertyValues("argusgate.nacos.enabled=true", "argusgate.nacos.password=DO-NOT-LOG-THIS")
                .run(application -> {
                    assertThat(application).hasFailed();
                    assertThat(application.getStartupFailure()).hasRootCauseMessage(
                            "argusgate.nacos.username is required when enabled");
                    assertThat(application.getStartupFailure()).hasMessageNotContaining("DO-NOT-LOG-THIS");
                    verifyNoInteractions(factory);
                });
    }

    @Test
    void registersActualPortWeightAndSafeEphemeralMetadataThenClosesOnce() throws Exception {
        DemoNacosProperties properties = properties();
        properties.getRegistration().setWeight(5);
        properties.getRegistration().setPort(19282);
        DemoNacosRegistration registration = registration(properties);
        verifyNoInteractions(factory);

        registration.onApplicationEvent(event(context, 19282));
        registration.onApplicationEvent(event(context, 19282));

        ArgumentCaptor<Instance> captured = ArgumentCaptor.forClass(Instance.class);
        verify(client).registerInstance(eq("demo-provider"), eq("DEFAULT_GROUP"), captured.capture());
        Instance instance = captured.getValue();
        assertThat(instance.getPort()).isEqualTo(19282);
        assertThat(instance.getIp()).isEqualTo("127.0.0.1");
        assertThat(instance.getWeight()).isEqualTo(5);
        assertThat(instance.isEphemeral()).isTrue();
        assertThat(instance.isEnabled()).isTrue();
        assertThat(instance.isHealthy()).isTrue();
        assertThat(instance.getMetadata()).containsExactlyEntriesOf(Map.of("scheme", "http"));

        registration.destroy();
        registration.destroy();
        registration.onApplicationEvent(event(context, 19282));
        var order = inOrder(client);
        order.verify(client).registerInstance("demo-provider", "DEFAULT_GROUP", instance);
        order.verify(client).deregisterInstance("demo-provider", "DEFAULT_GROUP", instance);
        order.verify(client).shutDown();
        verify(factory).create(any(Properties.class));
    }

    @Test
    void configuredGroupIsUsedForRegistrationAndDeregistration() throws Exception {
        DemoNacosProperties properties = properties();
        properties.getRegistration().setGroup("ARGUSGATE");
        DemoNacosRegistration registration = registration(properties);

        registration.onApplicationEvent(event(context, 19282));
        registration.destroy();

        verify(client).registerInstance(eq("demo-provider"), eq("ARGUSGATE"), any(Instance.class));
        verify(client).deregisterInstance(eq("demo-provider"), eq("ARGUSGATE"), any(Instance.class));
    }

    @Test
    void invalidGroupIsRejectedBeforeClientCreation() {
        DemoNacosProperties properties = properties();
        properties.getRegistration().setGroup("bad group");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new DemoNacosRegistration(properties, factory, context))
                .withMessageContaining("registration.group");
        verifyNoInteractions(factory, client);
    }

    @Test
    void randomListeningPortIsObtainedFromRealWebServerEvent() throws Exception {
        when(factory.create(any())).thenReturn(client);
        try (var application = new AnnotationConfigServletWebServerApplicationContext()) {
            application.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", Map.of(
                    "argusgate.nacos.enabled", "true", "argusgate.nacos.username", "test-user",
                    "argusgate.nacos.password", "test-password")));
            application.registerBean(TomcatServletWebServerFactory.class,
                    () -> new TomcatServletWebServerFactory(0));
            application.registerBean(DemoNacosConfiguration.NamingServiceFactory.class, () -> factory);
            application.register(DemoNacosConfiguration.class);
            application.refresh();
            int actualPort = application.getWebServer().getPort();
            assertThat(actualPort).isBetween(1, 65535);
            ArgumentCaptor<Instance> captured = ArgumentCaptor.forClass(Instance.class);
            verify(client).registerInstance(eq("demo-provider"), eq("DEFAULT_GROUP"), captured.capture());
            assertThat(captured.getValue().getPort()).isEqualTo(actualPort);
        }
        verify(client).shutDown();
    }

    @Test
    void ignoresOtherApplicationContexts() throws Exception {
        DemoNacosRegistration registration = registration(properties());
        registration.onApplicationEvent(event(mock(ServletWebServerApplicationContext.class), 19282));
        registration.destroy();
        verifyNoInteractions(factory, client);
    }

    @Test
    void explicitPortMustMatchActualPortBeforeCreatingClient() throws Exception {
        DemoNacosProperties properties = properties();
        properties.getRegistration().setPort(19282);
        DemoNacosRegistration registration = registration(properties);
        assertThatIllegalStateException().isThrownBy(() -> registration.onApplicationEvent(event(context, 19283)))
                .withMessageContaining("must match the actual HTTP listening port");
        registration.destroy();
        verifyNoInteractions(factory, client);
    }

    @Test
    void registrationFailureCleansUpAndDoesNotExposeSdkException() throws Exception {
        DemoNacosRegistration registration = registration(properties());
        doThrow(new NacosException(500, "password=DO-NOT-LOG-THIS"))
                .when(client).registerInstance(eq("demo-provider"), eq("DEFAULT_GROUP"), any(Instance.class));
        assertThatIllegalStateException().isThrownBy(() -> registration.onApplicationEvent(event(context, 19282)))
                .withMessage("Demo Nacos registration failed; client resources released")
                .withNoCause().withMessageNotContaining("DO-NOT-LOG-THIS");
        verify(client).deregisterInstance(eq("demo-provider"), eq("DEFAULT_GROUP"), any(Instance.class));
        verify(client).shutDown();
        registration.destroy();
        verify(client).shutDown();
    }

    @Test
    void clientCreationFailureIsSafeAndDoesNotTryToCloseMissingClient() throws Exception {
        when(factory.create(any())).thenThrow(new NacosException(500, "password=DO-NOT-LOG-THIS"));
        DemoNacosRegistration registration = new DemoNacosRegistration(properties(), factory, context);
        assertThatIllegalStateException().isThrownBy(() -> registration.onApplicationEvent(event(context, 19282)))
                .withNoCause().withMessageNotContaining("DO-NOT-LOG-THIS");
        registration.destroy();
        verifyNoInteractions(client);
    }

    @Test
    void deregistrationFailureStillShutsDownAndShutdownFailureDoesNotEscape() throws Exception {
        DemoNacosRegistration registration = registration(properties());
        registration.onApplicationEvent(event(context, 19282));
        doThrow(new NacosException(500, "password=DO-NOT-LOG-THIS"))
                .when(client).deregisterInstance(eq("demo-provider"), eq("DEFAULT_GROUP"), any(Instance.class));
        doThrow(new NacosException(500, "password=DO-NOT-LOG-THIS")).when(client).shutDown();
        assertThatCode(registration::destroy).doesNotThrowAnyException();
        verify(client).shutDown();
    }

    @Test
    void closeBeforeServerStartupNeverCreatesClient() throws Exception {
        DemoNacosRegistration registration = registration(properties());
        registration.destroy();
        registration.onApplicationEvent(event(context, 19282));
        verifyNoInteractions(factory, client);
    }

    private DemoNacosRegistration registration(DemoNacosProperties properties) throws Exception {
        when(factory.create(any())).thenReturn(client);
        return new DemoNacosRegistration(properties, factory, context);
    }

    private static DemoNacosProperties properties() {
        DemoNacosProperties properties = new DemoNacosProperties();
        properties.setUsername("test-user");
        properties.setPassword("test-password");
        return properties;
    }

    private static ServletWebServerInitializedEvent event(ServletWebServerApplicationContext application, int port) {
        WebServer server = mock(WebServer.class);
        when(server.getPort()).thenReturn(port);
        return new ServletWebServerInitializedEvent(server, application);
    }
}
