package com.pppp.argusgate.demo.dubbo;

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
        assertThatCode(() -> properties.validate(DemoDubboLifecycleTest.properties())).doesNotThrowAnyException();
        properties.setPort(0);
        assertThatCode(() -> properties.validate(DemoDubboLifecycleTest.properties())).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 65536})
    void invalidPortIsRejected(int port) {
        DemoDubboProperties properties = new DemoDubboProperties();
        properties.setPort(port);
        assertThatIllegalArgumentException().isThrownBy(() -> properties.validate(DemoDubboLifecycleTest.properties()))
                .withMessageContaining("argusgate.demo.dubbo.port");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "bad name", "demo-provider"})
    void invalidOrHttpServiceNameIsRejected(String name) {
        DemoDubboProperties properties = new DemoDubboProperties();
        properties.setServiceName(name);
        assertThatIllegalArgumentException().isThrownBy(() -> properties.validate(DemoDubboLifecycleTest.properties()))
                .withMessageContaining("argusgate.demo.dubbo.service-name");
    }

    @Test
    void disabledNacosIsRejected() {
        var nacos = DemoDubboLifecycleTest.properties();
        nacos.setEnabled(false);
        assertThatIllegalArgumentException().isThrownBy(() -> new DemoDubboProperties().validate(nacos))
                .withMessageContaining("requires argusgate.nacos.enabled=true");
    }
}
