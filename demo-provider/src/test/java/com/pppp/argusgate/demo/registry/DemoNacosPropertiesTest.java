package com.pppp.argusgate.demo.registry;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class DemoNacosPropertiesTest {

    @Test
    void defaultsDisableRegistrationAndUseActualPort() {
        DemoNacosProperties properties = new DemoNacosProperties();
        assertThat(properties.isEnabled()).isFalse();
        assertThat(properties.getNamespace()).isEqualTo("public");
        assertThat(properties.getRegistration().getGroup()).isEqualTo("DEFAULT_GROUP");
        assertThat(properties.getRegistration().getPort()).isNull();
        assertThat(properties.getRegistration().getWeight()).isEqualTo(1.0);
    }

    @Test
    void convertsOnlySdkConnectionProperties() {
        DemoNacosProperties properties = validProperties();
        assertThat(properties.clientProperties()).containsEntry("serverAddr", "127.0.0.1:8848")
                .containsEntry("namespace", "public").containsEntry("username", "test-user")
                .containsEntry("password", "test-password").hasSize(4);
    }

    @ParameterizedTest
    @ValueSource(doubles = {0, -1, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY})
    void rejectsNonPositiveOrNonFiniteWeight(double weight) {
        DemoNacosProperties properties = validProperties();
        properties.getRegistration().setWeight(weight);
        assertThatIllegalArgumentException().isThrownBy(properties::validate)
                .withMessageContaining("registration.weight");
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1, 65536})
    void rejectsInvalidExplicitPort(int port) {
        DemoNacosProperties properties = validProperties();
        properties.getRegistration().setPort(port);
        assertThatIllegalArgumentException().isThrownBy(properties::validate)
                .withMessageContaining("registration.port");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "localhost", "127.0.0.999", "http://127.0.0.1", "::secret%eth0", "a:b:c"})
    void rejectsInvalidIpWithoutDnsLookup(String ip) {
        DemoNacosProperties properties = validProperties();
        properties.getRegistration().setIp(ip);
        assertThatIllegalArgumentException().isThrownBy(properties::validate)
                .withMessageContaining("registration.ip");
    }

    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.1", "192.168.1.2", "::1", "2001:db8::1"})
    void acceptsIpLiterals(String ip) {
        DemoNacosProperties properties = validProperties();
        properties.getRegistration().setIp(ip);
        assertThatCode(properties::validate).doesNotThrowAnyException();
    }

    @Test
    void requiredFieldsProduceSafeErrors() {
        DemoNacosProperties properties = validProperties();
        properties.setPassword("DO-NOT-LOG-THIS");
        properties.setUsername(" ");
        assertThatIllegalArgumentException().isThrownBy(properties::validate)
                .withMessageContaining("username").withMessageNotContaining("DO-NOT-LOG-THIS");
        properties.setUsername("test-user");
        properties.setPassword(" ");
        assertThatIllegalArgumentException().isThrownBy(properties::validate)
                .withMessage("argusgate.nacos.password is required when enabled");
        properties.setPassword("test-password");
        properties.setNamespace("");
        assertThatIllegalArgumentException().isThrownBy(properties::validate).withMessageContaining("namespace");
        properties.setNamespace("public");
        properties.setServerAddr("");
        assertThatIllegalArgumentException().isThrownBy(properties::validate).withMessageContaining("server-addr");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "demo/provider", "demo provider", "demo@provider"})
    void rejectsUnsafeServiceNames(String serviceName) {
        DemoNacosProperties properties = validProperties();
        properties.getRegistration().setServiceName(serviceName);
        assertThatIllegalArgumentException().isThrownBy(properties::validate)
                .withMessageContaining("registration.service-name");
    }

    @ParameterizedTest
    @ValueSource(strings = {"DEFAULT_GROUP", "ARGUSGATE", "my.group-v1_2"})
    void acceptsSafeRegistrationGroups(String group) {
        DemoNacosProperties properties = validProperties();
        properties.getRegistration().setGroup(group);
        assertThatCode(properties::validate).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "group name", "group/name", "group=name", "group\tname"})
    void rejectsUnsafeRegistrationGroups(String group) {
        DemoNacosProperties properties = validProperties();
        properties.getRegistration().setGroup(group);
        assertThatIllegalArgumentException().isThrownBy(properties::validate)
                .withMessageContaining("registration.group");
    }

    @Test
    void rejectsRegistrationGroupLongerThan128Characters() {
        DemoNacosProperties properties = validProperties();
        properties.getRegistration().setGroup("a".repeat(129));
        assertThatIllegalArgumentException().isThrownBy(properties::validate)
                .withMessageContaining("registration.group");
    }

    private static DemoNacosProperties validProperties() {
        DemoNacosProperties properties = new DemoNacosProperties();
        properties.setUsername("test-user");
        properties.setPassword("test-password");
        return properties;
    }
}
