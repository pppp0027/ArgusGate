package com.pppp.argusgate.core.registry.nacos;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.alibaba.nacos.api.exception.NacosException;
import com.alibaba.nacos.api.naming.NamingService;
import com.alibaba.nacos.api.naming.listener.EventListener;
import com.alibaba.nacos.api.naming.listener.NamingEvent;
import com.alibaba.nacos.api.naming.pojo.Instance;
import com.pppp.argusgate.core.registry.ServiceVersionStatus;
import com.pppp.argusgate.core.registry.UpstreamInstance;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class NacosServiceDiscoveryClientTest {

    private final NamingService naming = mock(NamingService.class);

    @Test
    void convertsAndFiltersSdkInstancesWithSchemeMetadataAndStableFallbackId() throws Exception {
        Instance healthy = sdk("10.0.0.1", 8082, 5, true, true, Map.of("scheme", "https"));
        healthy.setClusterName("DEFAULT");
        Instance invalid = sdk("10.0.0.2", 0, 1, true, true, Map.of("scheme", "http", "password", "secret"));
        when(naming.getAllInstances("demo", "DEFAULT_GROUP", false)).thenReturn(List.of(healthy, invalid));
        NacosServiceDiscoveryClient client = new NacosServiceDiscoveryClient(naming, "DEFAULT_GROUP");
        List<UpstreamInstance> instances = client.instances("demo");
        assertThat(instances).singleElement().satisfies(instance -> {
            assertThat(instance.instanceId()).isEqualTo("demo:DEFAULT:10.0.0.1:8082");
            assertThat(instance.scheme()).isEqualTo("https");
            assertThat(instance.weight()).isEqualTo(5);
            assertThat(instance.selectable()).isTrue();
        });
        client.close();
        verify(naming).shutDown();
    }

    @Test
    void retainsNacosDefaultEphemeralInstanceIdentifierFormat() throws Exception {
        Instance ephemeral = sdk("127.0.0.1", 8082, 5, true, true, Map.of("scheme", "http"));
        ephemeral.setClusterName("DEFAULT");
        ephemeral.setInstanceId("127.0.0.1#8082#DEFAULT#DEFAULT_GROUP@@demo-provider");
        when(naming.getAllInstances("demo-provider", "DEFAULT_GROUP", false)).thenReturn(List.of(ephemeral));
        NacosServiceDiscoveryClient client = new NacosServiceDiscoveryClient(naming, "DEFAULT_GROUP");
        try {
            assertThat(client.instances("demo-provider")).singleElement().satisfies(instance -> {
                assertThat(instance.instanceId()).isEqualTo("127.0.0.1#8082#DEFAULT#DEFAULT_GROUP@@demo-provider");
                assertThat(instance.selectable()).isTrue();
            });
        } finally {
            client.close();
        }
    }

    @Test
    void readsOnlyTheServiceVersionMetadataAndKeepsInvalidValuesOutOfGraySelection() throws Exception {
        Instance valid = sdk("10.0.0.1", 8082, 1, true, true,
                Map.of("scheme", "http", "argusgate.service.version", "v2", "password", "secret"));
        valid.setInstanceId("valid");
        Instance invalid = sdk("10.0.0.2", 8083, 1, true, true,
                Map.of("argusgate.service.version", "v 2"));
        invalid.setInstanceId("invalid");
        Instance absent = sdk("10.0.0.3", 8084, 1, true, true, Map.of());
        absent.setInstanceId("absent");
        when(naming.getAllInstances("demo", "DEFAULT_GROUP", false))
                .thenReturn(List.of(valid, invalid, absent));
        NacosServiceDiscoveryClient client = new NacosServiceDiscoveryClient(naming, "DEFAULT_GROUP");
        try {
            List<UpstreamInstance> instances = client.instances("demo");
            assertThat(instances).hasSize(3);
            assertThat(instances).filteredOn(instance -> instance.instanceId().equals("valid"))
                    .singleElement().satisfies(instance -> {
                        assertThat(instance.versionStatus()).isEqualTo(ServiceVersionStatus.VALID);
                        assertThat(instance.serviceVersion()).isEqualTo("v2");
                        assertThat(instance.grayEligible()).isTrue();
                        assertThat(instance.hasServiceVersion("v2")).isTrue();
                    });
            assertThat(instances).filteredOn(instance -> instance.instanceId().equals("invalid"))
                    .singleElement().satisfies(instance -> {
                        assertThat(instance.versionStatus()).isEqualTo(ServiceVersionStatus.INVALID);
                        assertThat(instance.serviceVersion()).isNull();
                        assertThat(instance.selectable()).isTrue();
                        assertThat(instance.grayEligible()).isFalse();
                    });
            assertThat(instances).filteredOn(instance -> instance.instanceId().equals("absent"))
                    .singleElement().satisfies(instance -> {
                        assertThat(instance.versionStatus()).isEqualTo(ServiceVersionStatus.ABSENT);
                        assertThat(instance.serviceVersion()).isNull();
                        assertThat(instance.grayEligible()).isFalse();
                    });
        } finally {
            client.close();
        }
    }

    @Test
    void subscribeAndUnsubscribeReuseTheSameSdkListenerAndDeliverConvertedLists() throws Exception {
        NacosServiceDiscoveryClient client = new NacosServiceDiscoveryClient(naming, "DEFAULT_GROUP");
        Consumer<List<UpstreamInstance>> consumer = mockConsumer();
        client.subscribe("demo", consumer);
        ArgumentCaptor<EventListener> listener = ArgumentCaptor.forClass(EventListener.class);
        verify(naming).subscribe(eq("demo"), eq("DEFAULT_GROUP"), listener.capture());
        NamingEvent event = mock(NamingEvent.class);
        when(event.getInstances()).thenReturn(List.of(sdk("10.0.0.1", 8082, 1, true, true, Map.of())));
        listener.getValue().onEvent(event);
        verify(consumer).accept(any());
        client.subscribe("demo", consumer);
        client.unsubscribe("demo", consumer);
        verify(naming).unsubscribe(eq("demo"), eq("DEFAULT_GROUP"), eq(listener.getValue()));
        client.close();
        verify(naming).shutDown();
    }

    @Test
    void sdkFailuresAreWrappedWithoutOriginalMessages() throws Exception {
        doThrow(new NacosException(500, "token=private-value")).when(naming)
                .subscribe(eq("demo"), eq("DEFAULT_GROUP"), any(EventListener.class));
        NacosServiceDiscoveryClient client = new NacosServiceDiscoveryClient(naming, "DEFAULT_GROUP");
        try {
            assertThatThrownBy(() -> client.subscribe("demo", instances -> { }))
                    .isInstanceOf(IllegalStateException.class).hasNoCause()
                    .hasMessageNotContaining("private-value");
        } finally {
            client.close();
        }
    }

    @Test
    void malformedSdkInstanceLogsOnlyCounts() throws Exception {
        Logger logger = (Logger) LoggerFactory.getLogger(NacosServiceDiscoveryClient.class);
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        logger.addAppender(logs);
        try {
            Instance invalid = sdk("", 8082, 1, true, true, Map.of("password", "secret-value"));
            when(naming.getAllInstances("demo", "DEFAULT_GROUP", false)).thenReturn(List.of(invalid));
            NacosServiceDiscoveryClient client = new NacosServiceDiscoveryClient(naming, "DEFAULT_GROUP");
            assertThat(client.instances("demo")).isEmpty();
            verify(naming).getAllInstances("demo", "DEFAULT_GROUP", false);
            assertThat(logs.list).allSatisfy(event ->
                    assertThat(event.getFormattedMessage()).doesNotContain("secret-value"));
            client.close();
        } finally {
            logger.detachAppender(logs);
            logs.stop();
        }
    }

    private static Consumer<List<UpstreamInstance>> mockConsumer() {
        @SuppressWarnings("unchecked")
        Consumer<List<UpstreamInstance>> consumer = mock(Consumer.class);
        return consumer;
    }

    private static Instance sdk(String host, int port, double weight, boolean healthy, boolean enabled,
                                Map<String, String> metadata) {
        Instance instance = new Instance();
        instance.setIp(host);
        instance.setPort(port);
        instance.setWeight(weight);
        instance.setHealthy(healthy);
        instance.setEnabled(enabled);
        instance.setMetadata(metadata);
        return instance;
    }
}
