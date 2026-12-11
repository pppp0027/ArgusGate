package com.pppp.argusgate.sdk.nacos;

import com.alibaba.nacos.api.naming.NamingService;
import com.alibaba.nacos.api.naming.pojo.Instance;
import com.alibaba.nacos.client.naming.remote.gprc.NamingGrpcClientProxy;
import com.alibaba.nacos.client.naming.remote.gprc.redo.NamingGrpcRedoService;
import com.alibaba.nacos.client.naming.remote.gprc.redo.data.BatchInstanceRedoData;
import com.pppp.argusgate.sdk.annotation.ArgusGateProtocol;
import com.pppp.argusgate.sdk.config.ArgusGateSdkProperties;
import com.pppp.argusgate.sdk.registration.ServiceEndpoint;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(OutputCaptureExtension.class)
class NacosRegistrationClientTest {
    @Test
    void factoryIsLazyAndInstanceFieldsAreCorrect() throws Exception {
        NamingService naming = mock(NamingService.class);
        AtomicInteger creations = new AtomicInteger();
        ArgusGateSdkProperties properties = properties();
        NacosRegistrationClientFactory factory = new NacosRegistrationClientFactory(properties, connection -> {
            creations.incrementAndGet();
            assertThat(connection).containsEntry("serverAddr", "localhost:8848")
                    .containsEntry("namespace", "public").containsEntry("username", "user")
                    .containsEntry("password", "DO-NOT-LOG-THIS");
            return naming;
        });
        assertThat(creations).hasValue(0);
        var client = factory.create();
        ServiceEndpoint first = endpoint(8080);
        ServiceEndpoint second = endpoint(8081);
        client.register(List.of(first, second));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Instance>> captor = ArgumentCaptor.forClass(List.class);
        verify(naming).batchRegisterInstance(eq("service"), eq("group"), captor.capture());
        verify(naming, never()).registerInstance(anyString(), anyString(), any(Instance.class));
        assertThat(captor.getValue()).extracting(Instance::getPort).containsExactly(8080, 8081);
        Instance instance = captor.getValue().get(0);
        assertThat(instance.getIp()).isEqualTo("::1");
        assertThat(instance.getWeight()).isEqualTo(5.0);
        assertThat(instance.isEnabled()).isTrue();
        assertThat(instance.isHealthy()).isTrue();
        assertThat(instance.isEphemeral()).isTrue();
        assertThat(instance.getMetadata()).containsExactlyInAnyOrderEntriesOf(first.metadata());
        client.close();
        verify(naming).shutDown();
        assertThat(creations).hasValue(1);
    }

    @Test
    void deregistrationContinuesAfterFailureInReversePortOrderAndDoesNotLogCause(CapturedOutput output)
            throws Exception {
        NamingService naming = mock(NamingService.class);
        doThrow(new IllegalStateException("password=DO-NOT-LOG-THIS"))
                .when(naming).deregisterInstance(eq("service"), eq("group"), argThat(instance -> instance.getPort() == 8081));
        NacosRegistrationClient client = new NacosRegistrationClient(naming);
        client.deregister(List.of(endpoint(8080), endpoint(8081)));
        var order = inOrder(naming);
        order.verify(naming).deregisterInstance(eq("service"), eq("group"), argThat(instance -> instance.getPort() == 8081));
        order.verify(naming).deregisterInstance(eq("service"), eq("group"), argThat(instance -> instance.getPort() == 8080));
        client.close();
        order.verify(naming).shutDown();
        assertThat(output.getAll()).doesNotContain("DO-NOT-LOG-THIS");
    }

    @Test
    void pinnedClientRetainsBothPortsForRedoAndRemovesThemWithoutLosingOtherPorts() throws Exception {
        // Exercise the pinned client's real cache and batch removal code, bypassing constructors and all I/O.
        NamingGrpcRedoService redo = mock(NamingGrpcRedoService.class, CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(redo, "registeredInstances", new ConcurrentHashMap<>());
        NamingGrpcClientProxy proxy = mock(NamingGrpcClientProxy.class, CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(proxy, "redoService", redo);
        doNothing().when(proxy).doBatchRegisterService(anyString(), anyString(), anyList());
        NamingService naming = mock(NamingService.class);
        doAnswer(call -> {
            proxy.batchRegisterService(call.getArgument(0), call.getArgument(1), call.getArgument(2));
            return null;
        }).when(naming).batchRegisterInstance(anyString(), anyString(), anyList());
        doAnswer(call -> {
            proxy.deregisterService(call.getArgument(0), call.getArgument(1), call.getArgument(2));
            return null;
        }).when(naming).deregisterInstance(anyString(), anyString(), any(Instance.class));
        NacosRegistrationClient client = new NacosRegistrationClient(naming);
        client.register(List.of(endpoint(8080), endpoint(8081)));
        assertThat(redo.getRegisteredInstances()).hasSize(1);
        BatchInstanceRedoData data = (BatchInstanceRedoData) redo.getRegisteredInstances().values().iterator().next();
        assertThat(data.getInstances()).extracting(Instance::getPort).containsExactly(8080, 8081);
        client.deregister(List.of(endpoint(8081)));
        data = (BatchInstanceRedoData) redo.getRegisteredInstances().values().iterator().next();
        assertThat(data.getInstances()).extracting(Instance::getPort).containsExactly(8080);
        client.deregister(List.of(endpoint(8080)));
        data = (BatchInstanceRedoData) redo.getRegisteredInstances().values().iterator().next();
        assertThat(data.getInstances()).isEmpty();
        verify(proxy, never()).doDeregisterService(anyString(), anyString(), any(Instance.class));
    }

    private static ServiceEndpoint endpoint(int port) {
        return new ServiceEndpoint("service", ArgusGateProtocol.HTTP, "group", "::1", port, 5.0,
                Map.of("scheme", "http", "argusgate.sdk.version", "1", "argusgate.service.version", "v1", "zone", "a"));
    }

    private static ArgusGateSdkProperties properties() {
        ArgusGateSdkProperties properties = new ArgusGateSdkProperties();
        properties.getNacos().setServerAddr("localhost:8848");
        properties.getNacos().setNamespace("public");
        properties.getNacos().setUsername("user");
        properties.getNacos().setPassword("DO-NOT-LOG-THIS");
        return properties;
    }
}
