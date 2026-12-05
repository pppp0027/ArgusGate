package com.pppp.argusgate.core.config.nacos;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;

import com.alibaba.nacos.api.config.ConfigService;
import com.alibaba.nacos.api.config.listener.Listener;
import com.alibaba.nacos.api.exception.NacosException;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class NacosConfigClientAdapterTest {

    private static final String DATA_ID = "argusgate-gateway.json";
    private static final String GROUP = "ARGUSGATE";

    @Test
    void readUsesSignedListenerDirectlyInsteadOfCacheCapableGetConfig() throws Exception {
        ConfigService service = mock(ConfigService.class);
        when(service.getConfigAndSignListener(eq(DATA_ID), eq(GROUP), eq(5000L), any(Listener.class)))
                .thenReturn("remote-content");
        NacosConfigClientAdapter adapter = new NacosConfigClientAdapter(
                service, DATA_ID, GROUP, Duration.ofSeconds(5));
        AtomicReference<String> received = new AtomicReference<>();

        assertThat(adapter.readAndListen(received::set)).isEqualTo("remote-content");

        ArgumentCaptor<Listener> listener = ArgumentCaptor.forClass(Listener.class);
        verify(service).getConfigAndSignListener(eq(DATA_ID), eq(GROUP), eq(5000L), listener.capture());
        verify(service, never()).getConfig(anyString(), anyString(), anyLong());
        assertThat(listener.getValue().getExecutor()).isNull();
        listener.getValue().receiveConfigInfo("changed-content");
        assertThat(received).hasValue("changed-content");

        adapter.close();
        verify(service).removeListener(eq(DATA_ID), eq(GROUP), same(listener.getValue()));
        verify(service).shutDown();
    }

    @Test
    void initialReadFailureFailsWithoutFallbackOrLeakingSdkDetails() throws Exception {
        ConfigService service = mock(ConfigService.class);
        when(service.getConfigAndSignListener(eq(DATA_ID), eq(GROUP), eq(1000L), any(Listener.class)))
                .thenThrow(new NacosException(NacosException.SERVER_ERROR, "sdk-private-value"));
        NacosConfigClientAdapter adapter = new NacosConfigClientAdapter(
                service, DATA_ID, GROUP, Duration.ofMillis(1000));

        assertThatIllegalStateException().isThrownBy(() -> adapter.readAndListen(ignored -> { }))
                .withMessage("Nacos initial remote configuration query failed")
                .withMessageNotContaining("sdk-private-value");
        verify(service, never()).getConfig(anyString(), anyString(), anyLong());
        verify(service).shutDown();
    }

    @Test
    void closeIsIdempotentAndRejectsFurtherReads() throws Exception {
        ConfigService service = mock(ConfigService.class);
        when(service.getConfigAndSignListener(eq(DATA_ID), eq(GROUP), eq(5000L), any(Listener.class)))
                .thenReturn("remote-content");
        NacosConfigClientAdapter adapter = new NacosConfigClientAdapter(
                service, DATA_ID, GROUP, Duration.ofSeconds(5));
        adapter.readAndListen(ignored -> { });

        adapter.close();
        adapter.close();

        verify(service, times(1)).shutDown();
        assertThatIllegalStateException().isThrownBy(() -> adapter.readAndListen(ignored -> { }));
    }
}
