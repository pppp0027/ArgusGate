package com.pppp.argusgate.sdk.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SdkConfigurationValidatorTest {
    private final SdkConfigurationValidator validator = new SdkConfigurationValidator();

    @Test
    void bindsNestedJavaBeanPropertiesAndKeepsSafeDefaults() {
        new ApplicationContextRunner().withUserConfiguration(PropertiesConfiguration.class)
                .withPropertyValues("argusgate.sdk.enabled=true", "argusgate.sdk.fail-fast=false",
                        "argusgate.sdk.nacos.server-addr=nacos.test:8848", "argusgate.sdk.nacos.namespace=tenant",
                        "argusgate.sdk.nacos.username=test-user", "argusgate.sdk.nacos.password=test-secret",
                        "argusgate.sdk.registration.group=demo", "argusgate.sdk.registration.ip=::1",
                        "argusgate.sdk.registration.weight=2.5", "argusgate.sdk.registration.metadata.zone=east")
                .run(context -> {
                    ArgusGateSdkProperties properties = context.getBean(ArgusGateSdkProperties.class);
                    assertThat(properties.isEnabled()).isTrue();
                    assertThat(properties.isFailFast()).isFalse();
                    assertThat(properties.getNacos().getServerAddr()).isEqualTo("nacos.test:8848");
                    assertThat(properties.getNacos().getNamespace()).isEqualTo("tenant");
                    assertThat(properties.getNacos().getUsername()).isEqualTo("test-user");
                    assertThat(properties.getNacos().getPassword()).isEqualTo("test-secret");
                    assertThat(properties.getRegistration().getGroup()).isEqualTo("demo");
                    assertThat(properties.getRegistration().getWeight()).isEqualTo(2.5);
                    assertThat(properties.getRegistration().getMetadata()).containsEntry("zone", "east");
                    assertThatCode(() -> validator.validate(properties)).doesNotThrowAnyException();
                    assertThat(properties.toString()).doesNotContain("test-secret", "test-user", "nacos.test");
                    assertThat(properties.getNacos().toString()).doesNotContain("test-secret", "test-user", "nacos.test");
                });
        ArgusGateSdkProperties defaults = new ArgusGateSdkProperties();
        assertThat(defaults.isEnabled()).isFalse();
        assertThat(defaults.isFailFast()).isTrue();
        assertThat(defaults.getRegistration().getIp()).isNull();
        assertThat(defaults.getNacos().getUsername()).isNull();
        assertThat(defaults.getNacos().getPassword()).isNull();
        assertThatCode(() -> validator.validate(defaults)).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {"localhost:8848", "127.0.0.1:8848,nacos.test:8849", "[::1]:8848"})
    void acceptsServerHostPortLists(String address) {
        ArgusGateSdkProperties properties = valid();
        properties.getNacos().setServerAddr(address);
        assertThatCode(() -> validator.validate(properties)).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "http://secret.test:8848", "user:password@secret.test:8848",
            "secret.test:8848/", "secret.test:8848?token=secret", "secret.test:8848#secret",
            "secret.test", "secret.test:0", "secret.test:65536", "secret.test:8848,",
            " secret.test:8848", "secret.test:8848, other.test:8848", "secret.test:8848\n"})
    void rejectsUnsafeAddressesWithoutEchoOrCause(String address) {
        ArgusGateSdkProperties properties = valid();
        properties.getNacos().setServerAddr(address);
        assertThatThrownBy(() -> validator.validate(properties))
                .isInstanceOf(IllegalArgumentException.class).hasNoCause()
                .hasMessageContaining("nacos.server-addr").hasMessageNotContaining("secret");
    }

    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.1", "0.0.0.0", "255.255.255.255", "::1", "2001:db8::1", "::ffff:192.0.2.1"})
    void acceptsIpLiterals(String ip) {
        ArgusGateSdkProperties properties = valid();
        properties.getRegistration().setIp(ip);
        assertThatCode(() -> validator.validate(properties)).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {"localhost", "", "127.1", "256.1.1.1", "01.1.1.1", "[::1]", "fe80::1%eth0", "::::", " ::1"})
    void rejectsNonLiteralIps(String ip) {
        ArgusGateSdkProperties properties = valid();
        properties.getRegistration().setIp(ip);
        assertThatThrownBy(() -> validator.validate(properties)).hasNoCause().hasMessageContaining("registration.ip");
    }

    @Test
    void requiresExplicitIpCredentialsAndNestedConfiguration() {
        ArgusGateSdkProperties properties = valid();
        properties.getRegistration().setIp(null);
        ArgusGateSdkProperties missingIp = properties;
        assertThatThrownBy(() -> validator.validate(missingIp)).hasMessageContaining("registration.ip");
        properties = valid();
        properties.getNacos().setNamespace(" ");
        ArgusGateSdkProperties missingNamespace = properties;
        assertThatThrownBy(() -> validator.validate(missingNamespace)).hasMessageContaining("nacos.namespace");
        properties = valid();
        properties.getNacos().setUsername(null);
        ArgusGateSdkProperties missingUsername = properties;
        assertThatThrownBy(() -> validator.validate(missingUsername)).hasMessageContaining("nacos.username");
        properties = valid();
        properties.getNacos().setPassword(" ");
        ArgusGateSdkProperties missingPassword = properties;
        assertThatThrownBy(() -> validator.validate(missingPassword)).hasMessageContaining("nacos.password").hasNoCause();
        properties = valid();
        properties.setNacos(null);
        ArgusGateSdkProperties missingNacos = properties;
        assertThatThrownBy(() -> validator.validate(missingNacos)).hasMessageContaining("nacos");
        properties = valid();
        properties.setRegistration(null);
        ArgusGateSdkProperties missingRegistration = properties;
        assertThatThrownBy(() -> validator.validate(missingRegistration)).hasMessageContaining("registration");
    }

    @Test
    void validatesGroupWeightAndGlobalMetadata() {
        ArgusGateSdkProperties properties = valid();
        for (String group : new String[]{"", " ", "a/b", "g".repeat(129)}) {
            properties.getRegistration().setGroup(group);
            assertThatThrownBy(() -> validator.validate(properties)).hasMessageContaining("registration.group");
        }
        properties.getRegistration().setGroup("g".repeat(128));
        for (double weight : new double[]{0, -1, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY}) {
            properties.getRegistration().setWeight(weight);
            assertThatThrownBy(() -> validator.validate(properties)).hasMessageContaining("registration.weight");
        }
        properties.getRegistration().setWeight(1);
        for (String key : new String[]{"scheme", "argusgate.sdk.version", "argusgate.service.version", "bad/key", "k".repeat(65)}) {
            properties.getRegistration().setMetadata(Map.of(key, "valid"));
            assertThatThrownBy(() -> validator.validate(properties)).hasMessageContaining("metadata").hasNoCause();
        }
        for (String value : new String[]{"", " ", "two words", "control\u0001", "v".repeat(129), "nonbreaking space"}) {
            properties.getRegistration().setMetadata(Map.of("key", value));
            assertThatThrownBy(() -> validator.validate(properties)).hasMessageContaining("metadata").hasNoCause();
        }
        Map<String, String> metadata = new LinkedHashMap<>();
        for (int i = 0; i < 16; i++) {
            metadata.put("k" + i, "v".repeat(128));
        }
        properties.getRegistration().setMetadata(metadata);
        assertThatCode(() -> validator.validate(properties)).doesNotThrowAnyException();
        metadata.put("overflow", "v");
        assertThatThrownBy(() -> validator.validate(properties)).hasMessageContaining("at most 16");
    }

    private static ArgusGateSdkProperties valid() {
        ArgusGateSdkProperties properties = new ArgusGateSdkProperties();
        properties.setEnabled(true);
        properties.getNacos().setUsername("test-user");
        properties.getNacos().setPassword("test-secret");
        properties.getRegistration().setIp("127.0.0.1");
        return properties;
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(ArgusGateSdkProperties.class)
    static class PropertiesConfiguration { }
}
