package com.pppp.argusgate.center;

import com.alibaba.nacos.client.env.NacosClientProperties;
import com.alibaba.nacos.common.logging.NacosLoggingProperties;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.boot.SpringApplication;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mockStatic;

class NacosDefaultLoggingTest {

    @Test
    void mainDisablesNacosFileLoggingBeforeSpringStarts() {
        String enabled = ArgusGateCenterApplication.NACOS_DEFAULT_LOGGING_PROPERTY;
        String location = "nacos.logging.config";
        String previousEnabled = System.getProperty(enabled);
        String previousLocation = System.getProperty(location);
        String[] args = {"--test-entry-only"};
        try (MockedStatic<SpringApplication> spring = mockStatic(SpringApplication.class)) {
            System.setProperty(enabled, "true");
            System.clearProperty(location);
            spring.when(() -> SpringApplication.run(ArgusGateCenterApplication.class, args))
                    .thenAnswer(invocation -> {
                        assertThat(System.getProperty(enabled)).isEqualTo("false");
                        NacosLoggingProperties logging = new NacosLoggingProperties("classpath:nacos-logback14.xml",
                                NacosClientProperties.PROTOTYPE.asProperties());
                        assertThat(logging.getLocation()).isNull();
                        return null;
                    });

            ArgusGateCenterApplication.main(args);

            spring.verify(() -> SpringApplication.run(ArgusGateCenterApplication.class, args));
            assertThat(System.getProperty(enabled)).isEqualTo("false");
        } finally {
            restore(enabled, previousEnabled);
            restore(location, previousLocation);
        }
    }

    private static void restore(String key, String previous) {
        if (previous == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, previous);
        }
    }
}
