package com.pppp.argusgate.demo.dubbo;

import com.alibaba.nacos.api.exception.NacosException;
import com.alibaba.nacos.api.naming.NamingService;
import com.alibaba.nacos.api.naming.pojo.Instance;
import com.pppp.argusgate.demo.registry.DemoNacosConfiguration;
import com.pppp.argusgate.demo.registry.DemoNacosConfiguration.NamingServiceFactory;
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.config.ReferenceConfig;
import org.apache.dubbo.config.RegistryConfig;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.rpc.service.GenericException;
import org.apache.dubbo.rpc.service.GenericService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.servlet.context.AnnotationConfigServletWebServerApplicationContext;
import org.springframework.core.env.MapPropertySource;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DemoDubboIntegrationTest {

    @Test
    void disabledByDefaultDoesNotCreateDubboLifecycle() {
        new ApplicationContextRunner().withUserConfiguration(DemoDubboConfiguration.class)
                .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(DemoDubboLifecycle.class));
    }

    @Test
    void randomPortExportServesGenericCallsAndHttpRegistrationRemainsSeparate() throws Exception {
        NamingService httpClient = mock(NamingService.class);
        NamingService dubboClient = mock(NamingService.class);
        NamingServiceFactory factory = mock(NamingServiceFactory.class);
        when(factory.create(any())).thenReturn(dubboClient, httpClient);
        Instance dubboInstance;
        try (var context = new AnnotationConfigServletWebServerApplicationContext()) {
            org.mockito.Mockito.doAnswer(invocation -> {
                // The container's existing HTTP health probe cannot pass before RPC registration.
                org.mockito.Mockito.verifyNoInteractions(httpClient);
                return null;
            }).when(dubboClient).registerInstance(eq("demo-dubbo-provider"), eq("DEFAULT_GROUP"), any(Instance.class));
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", Map.of(
                    "argusgate.nacos.enabled", "true", "argusgate.nacos.username", "test-user",
                    "argusgate.nacos.password", "test-password", "argusgate.demo.dubbo.enabled", "true",
                    "argusgate.demo.dubbo.port", "0")));
            context.registerBean(TomcatServletWebServerFactory.class, () -> new TomcatServletWebServerFactory(0));
            context.registerBean(NamingServiceFactory.class, () -> factory);
            context.register(DemoNacosConfiguration.class, DemoDubboConfiguration.class);
            context.refresh();
            assertThat(context.getBean(DemoDubboLifecycle.class).isRunning()).isTrue();
            ArgumentCaptor<Instance> http = ArgumentCaptor.forClass(Instance.class);
            ArgumentCaptor<Instance> dubbo = ArgumentCaptor.forClass(Instance.class);
            verify(httpClient).registerInstance(eq("demo-provider"), eq("DEFAULT_GROUP"), http.capture());
            verify(dubboClient).registerInstance(eq("demo-dubbo-provider"), eq("DEFAULT_GROUP"), dubbo.capture());
            assertThat(http.getValue().getPort()).isEqualTo(context.getWebServer().getPort());
            assertThat(http.getValue().getMetadata()).containsExactlyEntriesOf(Map.of("scheme", "http"));
            dubboInstance = dubbo.getValue();
            assertThat(dubboInstance.getPort()).isBetween(1, 65535).isNotEqualTo(context.getWebServer().getPort());
            assertThat(dubboInstance.getMetadata()).containsExactlyEntriesOf(Map.of("scheme", "dubbo"));
            invokeGenericService(dubboInstance.getPort());
        }
        verify(httpClient).deregisterInstance(eq("demo-provider"), eq("DEFAULT_GROUP"), any(Instance.class));
        verify(dubboClient).deregisterInstance("demo-dubbo-provider", "DEFAULT_GROUP", dubboInstance);
        verify(httpClient).shutDown();
        verify(dubboClient).shutDown();
        assertPortClosed(dubboInstance.getPort());
    }

    @Test
    void realExportIsReleasedWhenNamingRegistrationFails() throws Exception {
        NamingService client = mock(NamingService.class);
        NamingServiceFactory factory = properties -> client;
        ArgumentCaptor<Instance> captured = ArgumentCaptor.forClass(Instance.class);
        doThrow(new NacosException(500, "unsafe SDK details")).when(client)
                .registerInstance(eq("demo-dubbo-provider"), eq("DEFAULT_GROUP"), captured.capture());
        DemoDubboLifecycle lifecycle = new DemoDubboLifecycle(new DemoDubboServiceExport(0),
                new DemoDubboRegistration(DemoDubboLifecycleTest.properties(), factory, "demo-dubbo-provider"));
        assertThatIllegalStateException().isThrownBy(lifecycle::start)
                .withMessage("Demo Dubbo startup failed; resources released").withNoCause();
        assertThat(lifecycle.isRunning()).isFalse();
        verify(client).shutDown();
        assertPortClosed(captured.getValue().getPort());
    }

    private static void invokeGenericService(int port) {
        FrameworkModel framework = new FrameworkModel();
        ReferenceConfig<GenericService> reference = new ReferenceConfig<>(framework.newApplication().getDefaultModule());
        try {
            ApplicationConfig application = new ApplicationConfig("demo-generic-test");
            application.setQosEnable(false);
            reference.setApplication(application);
            reference.setRegistry(new RegistryConfig(RegistryConfig.NO_AVAILABLE));
            reference.setInterface(DemoEchoService.class.getName());
            reference.setGeneric("true");
            reference.setUrl("dubbo://127.0.0.1:" + port + "/" + DemoEchoService.class.getName());
            reference.setInjvm(false);
            reference.setCluster("failfast");
            reference.setRetries(0);
            reference.setTimeout(2000);
            GenericService generic = reference.get();
            assertThat(generic.$invoke("echo", new String[]{"java.lang.String"}, new Object[]{"hello"}))
                    .isEqualTo("echo:hello");
            assertThat(generic.$invoke("add", new String[]{"int", "int"}, new Object[]{2, 3})).isEqualTo(5);
            assertThat(generic.$invoke("delay", new String[]{"long"}, new Object[]{0L})).isEqualTo(0L);
            assertThatExceptionOfType(GenericException.class)
                    .isThrownBy(() -> generic.$invoke("fail", new String[0], new Object[0]));
        } finally {
            reference.destroy();
            framework.destroy();
        }
    }

    private static void assertPortClosed(int port) {
        try (Socket socket = new Socket()) {
            assertThatExceptionOfType(java.io.IOException.class)
                    .isThrownBy(() -> socket.connect(new InetSocketAddress("127.0.0.1", port), 500));
        } catch (java.io.IOException exception) {
            throw new AssertionError(exception);
        }
    }
}
