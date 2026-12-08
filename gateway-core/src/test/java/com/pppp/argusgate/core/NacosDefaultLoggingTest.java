package com.pppp.argusgate.core;

import com.alibaba.nacos.client.env.NacosClientProperties;
import com.alibaba.nacos.common.logging.NacosLoggingProperties;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class NacosDefaultLoggingTest {

    private static final String EXPLICIT_LOGGING_LOCATION = "nacos.logging.config";

    @Test
    void disablesNacosDefaultFileConfigurationBeforeSpringStarts() {
        String enabledProperty = ArgusGateCoreApplication.NACOS_DEFAULT_LOGGING_PROPERTY;
        String previousEnabled = System.getProperty(enabledProperty);
        String previousLocation = System.getProperty(EXPLICIT_LOGGING_LOCATION);
        try {
            System.clearProperty(enabledProperty);
            System.clearProperty(EXPLICIT_LOGGING_LOCATION);

            ArgusGateCoreApplication.disableNacosDefaultFileLogging();

            assertThat(System.getProperty(enabledProperty)).isEqualTo("false");
            NacosLoggingProperties loggingProperties = new NacosLoggingProperties(
                    "classpath:nacos-logback14.xml",
                    NacosClientProperties.PROTOTYPE.asProperties());
            assertThat(loggingProperties.getLocation()).isNull();
        } finally {
            restoreSystemProperty(enabledProperty, previousEnabled);
            restoreSystemProperty(EXPLICIT_LOGGING_LOCATION, previousLocation);
        }
    }

    private static void restoreSystemProperty(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }
}
