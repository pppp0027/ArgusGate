package com.pppp.argusgate.center.publication.nacos;

import java.time.Duration;

import com.alibaba.nacos.api.config.ConfigService;
import com.alibaba.nacos.api.config.listener.Listener;
import com.alibaba.nacos.api.exception.NacosException;
import com.pppp.argusgate.center.publication.RemoteConfig;
import com.pppp.argusgate.center.publication.RemoteConfigException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class NacosRemoteConfigPortTest {

    private static final String DATA_ID = "argusgate-gateway.json";
    private static final String GROUP = "ARGUSGATE";

    @Test
    void readUsesDirectServerQueryAndRemovesListener() throws Exception {
        ConfigService client = mock(ConfigService.class);
        when(client.getConfigAndSignListener(eq(DATA_ID), eq(GROUP), eq(1000L), any(Listener.class)))
                .thenReturn("{\"content\":true}");
        NacosRemoteConfigPort port = port(client);

        RemoteConfig config = port.read();

        assertThat(config.content()).isEqualTo("{\"content\":true}");
        assertThat(config.md5()).isEqualTo(RemoteConfig.md5("{\"content\":true}"));
        verify(client).removeListener(eq(DATA_ID), eq(GROUP), any(Listener.class));
        verify(client, never()).getConfig(any(), any(), anyLong());
    }

    @Test
    void missingRemoteContentIsEmpty() throws Exception {
        ConfigService client = mock(ConfigService.class);
        when(client.getConfigAndSignListener(eq(DATA_ID), eq(GROUP), eq(1000L), any(Listener.class)))
                .thenReturn(null);

        RemoteConfig config = port(client).read();

        assertThat(config.emptyContent()).isTrue();
        assertThat(config.md5()).isNull();
    }

    @Test
    void mapsServerErrorsAsRetryable() throws Exception {
        ConfigService client = mock(ConfigService.class);
        when(client.getConfigAndSignListener(eq(DATA_ID), eq(GROUP), eq(1000L), any(Listener.class)))
                .thenThrow(new NacosException(NacosException.SERVER_ERROR, "server details"));

        assertThatThrownBy(() -> port(client).read())
                .isInstanceOf(RemoteConfigException.class)
                .extracting(exception -> ((RemoteConfigException) exception).retryable())
                .isEqualTo(true);
    }

    @Test
    void mapsAuthorizationErrorsAsNonRetryable() throws Exception {
        ConfigService client = mock(ConfigService.class);
        when(client.getConfigAndSignListener(eq(DATA_ID), eq(GROUP), eq(1000L), any(Listener.class)))
                .thenThrow(new NacosException(NacosException.NO_RIGHT, "denied"));

        assertThatThrownBy(() -> port(client).read())
                .isInstanceOf(RemoteConfigException.class)
                .extracting(exception -> ((RemoteConfigException) exception).retryable())
                .isEqualTo(false);
    }

    @Test
    void createUsesUnconditionalPublishForTheFirstValue() throws Exception {
        ConfigService client = mock(ConfigService.class);
        when(client.publishConfig(DATA_ID, GROUP, "first")).thenReturn(true);
        NacosRemoteConfigPort port = port(client);

        port.create("first");

        verify(client).publishConfig(DATA_ID, GROUP, "first");
    }

    @Test
    void casPassesTheObservedRawMd5() throws Exception {
        ConfigService client = mock(ConfigService.class);
        when(client.publishConfigCas(DATA_ID, GROUP, "next", "raw-md5")).thenReturn(false);

        assertThat(port(client).cas("next", "raw-md5")).isFalse();

        verify(client).publishConfigCas(DATA_ID, GROUP, "next", "raw-md5");
    }

    private static NacosRemoteConfigPort port(ConfigService client) {
        return new NacosRemoteConfigPort(client, DATA_ID, GROUP, Duration.ofSeconds(1));
    }
}
