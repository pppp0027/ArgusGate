package com.pppp.argusgate.sdk.nacos;

import com.alibaba.nacos.client.env.NacosClientProperties;
import com.alibaba.nacos.common.logging.NacosLoggingProperties;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class NacosClientLoggingTest {
    @Test
    void hostCanDisableNacosDefaultFileLoggingBeforeCreatingClient() {
        String enabled = "nacos.logging.default.config.enabled";
        String location = "nacos.logging.config";
        String previousEnabled = System.getProperty(enabled);
        String previousLocation = System.getProperty(location);
        try {
            System.setProperty(enabled, "false");
            System.clearProperty(location);
            NacosLoggingProperties properties = new NacosLoggingProperties("classpath:nacos-logback14.xml",
                    NacosClientProperties.PROTOTYPE.asProperties());
            assertThat(properties.getLocation()).isNull();
        } finally {
            restore(enabled, previousEnabled);
            restore(location, previousLocation);
        }
    }

    private static void restore(String name, String value) {
        if (value == null) {
            System.clearProperty(name);
        } else {
            System.setProperty(name, value);
        }
    }
}
