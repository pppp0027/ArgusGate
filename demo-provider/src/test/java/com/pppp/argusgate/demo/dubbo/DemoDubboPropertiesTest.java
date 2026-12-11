package com.pppp.argusgate.demo.dubbo;

import com.pppp.argusgate.sdk.config.ArgusGateSdkProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class DemoDubboPropertiesTest {

    @Test
    void defaultsAreOptInAndUseAnIndependentServiceName() {
        DemoDubboProperties properties = new DemoDubboProperties();
        assertThat(properties.isEnabled()).isFalse();
        assertThat(properties.getPort()).isEqualTo(20880);
        assertThat(properties.getServiceName()).isEqualTo("demo-dubbo-provider");
        assertThatCode(() -> properties.validate(enabledSdk(), "demo-provider")).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 65536})
    void invalidPortIsRejected(int port) {
        DemoDubboProperties properties = new DemoDubboProperties();
        properties.setPort(port);
        assertThatIllegalArgumentException().isThrownBy(() -> properties.validate(enabledSdk(), "demo-provider"))
                .withMessageContaining("argusgate.demo.dubbo.port");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "bad name", "demo-provider"})
    void invalidOrHttpServiceNameIsRejected(String name) {
        DemoDubboProperties properties = new DemoDubboProperties();
        properties.setServiceName(name);
        assertThatIllegalArgumentException().isThrownBy(() -> properties.validate(enabledSdk(), "demo-provider"))
                .withMessageContaining("argusgate.demo.dubbo.service-name");
    }

    @Test
    void checksEffectiveHttpServiceName() {
        DemoDubboProperties properties = new DemoDubboProperties();
        properties.setServiceName("custom-http");
        assertThatIllegalArgumentException().isThrownBy(() -> properties.validate(enabledSdk(), "custom-http"))
                .withMessageContaining("must differ from the HTTP service name");
    }

    @Test
    void disabledSdkIsRejected() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new DemoDubboProperties().validate(new ArgusGateSdkProperties(), "demo-provider"))
                .withMessageContaining("requires argusgate.sdk.enabled=true");
    }

    private static ArgusGateSdkProperties enabledSdk() {
        ArgusGateSdkProperties sdk = new ArgusGateSdkProperties();
        sdk.setEnabled(true);
        return sdk;
    }
}
