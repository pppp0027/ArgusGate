package com.pppp.argusgate.demo.dubbo;

import com.alibaba.nacos.api.exception.NacosException;
import com.alibaba.nacos.api.naming.NamingService;
import com.alibaba.nacos.api.naming.pojo.Instance;
import com.pppp.argusgate.demo.registry.DemoNacosConfiguration.NamingServiceFactory;
import com.pppp.argusgate.demo.registry.DemoNacosProperties;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class DemoDubboLifecycleTest {

    private final NamingService client = mock(NamingService.class);
    private final NamingServiceFactory factory = mock(NamingServiceFactory.class);
    private final DemoDubboServiceExport service = mock(DemoDubboServiceExport.class);

    @Test
    void registersActualDubboPortBeforeRunningAndClosesInOrderOnce() throws Exception {
        DemoNacosProperties nacos = properties();
        nacos.getRegistration().setPort(8082); // The HTTP assertion must never become the RPC port.
        nacos.getRegistration().setGroup("ARGUSGATE");
        nacos.getRegistration().setWeight(5);
        DemoDubboLifecycle lifecycle = lifecycle(nacos);
        when(service.export()).thenReturn(23456);
        doAnswer(invocation -> {
            assertThat(lifecycle.isRunning()).isFalse();
            return null;
        }).when(client).registerInstance(eq("demo-dubbo-provider"), eq("ARGUSGATE"), any(Instance.class));

        lifecycle.start();
        lifecycle.start();
        assertThat(lifecycle.isRunning()).isTrue();
        assertThat(lifecycle.getPhase()).isZero();
        ArgumentCaptor<Instance> captured = ArgumentCaptor.forClass(Instance.class);
        verify(client).registerInstance(eq("demo-dubbo-provider"), eq("ARGUSGATE"), captured.capture());
        Instance instance = captured.getValue();
        assertThat(instance.getPort()).isEqualTo(23456);
        assertThat(instance.getIp()).isEqualTo("127.0.0.1");
        assertThat(instance.getWeight()).isEqualTo(5);
        assertThat(instance.isEphemeral()).isTrue();
        assertThat(instance.isHealthy()).isTrue();
        assertThat(instance.isEnabled()).isTrue();
        assertThat(instance.getMetadata()).containsExactlyEntriesOf(Map.of("scheme", "dubbo"));
        lifecycle.stop();
        lifecycle.destroy();
        lifecycle.start();
        assertThat(lifecycle.isRunning()).isFalse();
        var order = inOrder(service, factory, client);
        order.verify(service).export();
        order.verify(factory).create(any());
        order.verify(client).registerInstance("demo-dubbo-provider", "ARGUSGATE", instance);
        order.verify(client).deregisterInstance("demo-dubbo-provider", "ARGUSGATE", instance);
        order.verify(service).close();
        order.verify(client).shutDown();
        order.verifyNoMoreInteractions();
    }

    @Test
    void registrationFailureReleasesExportAndClientWithoutLeakingSdkText() throws Exception {
        DemoDubboLifecycle lifecycle = lifecycle(properties());
        when(service.export()).thenReturn(23456);
        doThrow(new NacosException(500, "password=DO-NOT-LOG-THIS"))
                .when(client).registerInstance(eq("demo-dubbo-provider"), eq("DEFAULT_GROUP"), any(Instance.class));
        assertThatIllegalStateException().isThrownBy(lifecycle::start)
                .withMessage("Demo Dubbo startup failed; resources released").withNoCause();
        assertThat(lifecycle.isRunning()).isFalse();
        var order = inOrder(client, service);
        order.verify(service).export();
        order.verify(client).registerInstance(eq("demo-dubbo-provider"), eq("DEFAULT_GROUP"), any(Instance.class));
        order.verify(client).deregisterInstance(eq("demo-dubbo-provider"), eq("DEFAULT_GROUP"), any(Instance.class));
        order.verify(service).close();
        order.verify(client).shutDown();
        lifecycle.stop();
        lifecycle.start();
        verify(service).export();
        verify(client).shutDown();
    }

    @Test
    void clientCreationFailureStillUnexports() throws Exception {
        when(factory.create(any())).thenThrow(new NacosException(500, "password=DO-NOT-LOG-THIS"));
        DemoDubboLifecycle lifecycle = new DemoDubboLifecycle(service,
                new DemoDubboRegistration(properties(), factory, "demo-dubbo-provider"));
        when(service.export()).thenReturn(23456);
        assertThatIllegalStateException().isThrownBy(lifecycle::start).withNoCause()
                .withMessage("Demo Dubbo startup failed; resources released");
        verify(service).close();
        verifyNoInteractions(client);
    }

    @Test
    void exportFailureCleansPartialResourcesBeforeCreatingNamingClient() throws Exception {
        DemoDubboLifecycle lifecycle = lifecycle(properties());
        when(service.export()).thenThrow(new IllegalStateException("unsafe SDK details"));
        assertThatIllegalStateException().isThrownBy(lifecycle::start)
                .withMessage("Demo Dubbo startup failed; resources released").withNoCause();
        verify(service).close();
        verifyNoInteractions(factory, client);
    }

    @Test
    void cleanupFailuresAreIsolatedAndRepeatedCloseDoesNotRetry() throws Exception {
        DemoDubboLifecycle lifecycle = lifecycle(properties());
        when(service.export()).thenReturn(23456);
        lifecycle.start();
        doThrow(new NacosException(500, "unsafe SDK details")).when(client)
                .deregisterInstance(eq("demo-dubbo-provider"), eq("DEFAULT_GROUP"), any(Instance.class));
        doThrow(new IllegalStateException("unsafe export details")).when(service).close();
        doThrow(new NacosException(500, "unsafe SDK details")).when(client).shutDown();
        assertThatCode(lifecycle::stop).doesNotThrowAnyException();
        lifecycle.destroy();
        verify(service).close();
        verify(client).shutDown();
        assertThat(lifecycle.isRunning()).isFalse();
    }

    @Test
    void closeBeforeStartNeverCreatesResources() throws Exception {
        DemoDubboLifecycle lifecycle = lifecycle(properties());
        lifecycle.stop();
        lifecycle.start();
        verify(service, never()).export();
        verify(service).close();
        verifyNoInteractions(factory, client);
    }

    private DemoDubboLifecycle lifecycle(DemoNacosProperties properties) throws Exception {
        when(factory.create(any())).thenReturn(client);
        return new DemoDubboLifecycle(service,
                new DemoDubboRegistration(properties, factory, "demo-dubbo-provider"));
    }

    static DemoNacosProperties properties() {
        DemoNacosProperties nacos = new DemoNacosProperties();
        nacos.setEnabled(true);
        nacos.setUsername("test-user");
        nacos.setPassword("test-password");
        return nacos;
    }
}
