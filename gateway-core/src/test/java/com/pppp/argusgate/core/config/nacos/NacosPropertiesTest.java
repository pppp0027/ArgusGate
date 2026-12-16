package com.pppp.argusgate.core.config.nacos;

import java.time.Duration;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class NacosPropertiesTest {

    @Test
    void defaultsBuildClientPropertiesWithCacheFallbackDisabled() {
        NacosProperties properties = new NacosProperties();
        properties.setUsername("nacos");
        properties.setPassword("test-only-password");

        properties.validate();

        var client = properties.clientProperties();
        assertThat(client.getProperty("serverAddr")).isEqualTo("127.0.0.1:8848");
        assertThat(client.getProperty("namespace")).isEqualTo("public");
        assertThat(client.getProperty("username")).isEqualTo("nacos");
        assertThat(client.getProperty("namingLoadCacheAtStart")).isEqualTo("false");
        assertThat(client.getProperty("namingPushEmptyProtection")).isEqualTo("false");
        assertThat(client.getProperty("namingRequestTimeout")).isEqualTo("3000");
        assertThat(properties.getConfig().getDataId()).isEqualTo("argusgate-gateway.json");
        assertThat(properties.getConfig().getGroup()).isEqualTo("ARGUSGATE");
        assertThat(properties.getDiscovery().getGroup()).isEqualTo("DEFAULT_GROUP");
        assertThat(properties.getDiscovery().getReconcileInterval()).isEqualTo(Duration.ofSeconds(15));
    }

    @Test
    void rejectsMissingCredentialsUnsafeAddressesAndOutOfRangeIntervals() {
        assertThatIllegalArgumentException().isThrownBy(() -> new NacosProperties().validate())
                .withMessageContaining("argusgate.nacos.username");
        assertThatIllegalArgumentException().isThrownBy(() -> validate("127.0.0.1", 1, 1, 0.2))
                .withMessageContaining("server-addr");
        assertThatIllegalArgumentException().isThrownBy(() -> validate("user@127.0.0.1:8848", 1, 1, 0.2))
                .withMessageContaining("server-addr");
        assertThatIllegalArgumentException().isThrownBy(() -> validate("127.0.0.1:0", 1, 1, 0.2))
                .withMessageContaining("server-addr");
        assertThatIllegalArgumentException().isThrownBy(() -> validate("127.0.0.1:8848", 2, 1, 0.2))
                .withMessageContaining("max-retry-delay");
        assertThatIllegalArgumentException().isThrownBy(() -> validate("127.0.0.1:8848", 1, 1, 1.1))
                .withMessageContaining("jitter");
    }

    @Test
    void rejectsDurationsOutsideTheSupportedBounds() {
        NacosProperties properties = credentials();
        properties.getConfig().setTimeout(Duration.ZERO);
        assertThatIllegalArgumentException().isThrownBy(properties::validate)
                .withMessageContaining("config.timeout");

        NacosProperties tooLong = credentials();
        tooLong.getDiscovery().setInitialRetryDelay(Duration.ofMinutes(6));
        assertThatIllegalArgumentException().isThrownBy(tooLong::validate)
                .withMessageContaining("initial-retry-delay");

        NacosProperties reconcileZero = credentials();
        reconcileZero.getDiscovery().setReconcileInterval(Duration.ZERO);
        assertThatIllegalArgumentException().isThrownBy(reconcileZero::validate)
                .withMessageContaining("reconcile-interval");
    }

    private static void validate(String address, int initialSeconds, int maxSeconds, double jitter) {
        NacosProperties properties = credentials();
        properties.setServerAddr(address);
        properties.getDiscovery().setInitialRetryDelay(Duration.ofSeconds(initialSeconds));
        properties.getDiscovery().setMaxRetryDelay(Duration.ofSeconds(maxSeconds));
        properties.getDiscovery().setJitter(jitter);
        properties.validate();
    }

    private static NacosProperties credentials() {
        NacosProperties properties = new NacosProperties();
        properties.setUsername("nacos");
        properties.setPassword("test-only-password");
        return properties;
    }
}
