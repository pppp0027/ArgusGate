package com.pppp.argusgate.demo;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class NacosDefaultLoggingTest {

    private static final String EXPLICIT_LOGGING_LOCATION = "nacos.logging.config";

    @Test
    void disablesNacosDefaultFileConfigurationBeforeSpringStarts() {
        String enabledProperty = DemoProviderApplication.NACOS_DEFAULT_LOGGING_PROPERTY;
        String previousEnabled = System.getProperty(enabledProperty);
        String previousLocation = System.getProperty(EXPLICIT_LOGGING_LOCATION);
        try {
            System.clearProperty(enabledProperty);
            System.clearProperty(EXPLICIT_LOGGING_LOCATION);

            DemoProviderApplication.disableNacosDefaultFileLogging();

            assertThat(System.getProperty(enabledProperty)).isEqualTo("false");
            assertThat(System.getProperty(EXPLICIT_LOGGING_LOCATION)).isNull();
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
