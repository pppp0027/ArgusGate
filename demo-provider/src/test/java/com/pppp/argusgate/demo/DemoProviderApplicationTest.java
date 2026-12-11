package com.pppp.argusgate.demo;

import com.pppp.argusgate.demo.dubbo.DemoEchoServiceImpl;
import com.pppp.argusgate.sdk.registration.RegistrationClientFactory;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"argusgate.sdk.enabled=false", "argusgate.demo.dubbo.enabled=false"})
@Import(DemoProviderApplicationTest.ClientConfiguration.class)
class DemoProviderApplicationTest {

    @Autowired
    private ApplicationContext context;
    @Autowired
    private TestRestTemplate http;
    @Autowired
    private RegistrationClientFactory factory;

    @Test
    void disabledSdkStartsHttpWithoutCreatingClientOrDubboImplementation() {
        assertThat(context.getBean(DemoProviderApplication.class)).isNotNull();
        assertThat(context.getBeansOfType(DemoEchoServiceImpl.class)).isEmpty();
        var response = http.getForEntity("/echo", String.class);
        assertThat(response.getStatusCode().is2xxSuccessful()).isTrue();
        assertThat(response.getBody()).contains("\"method\":\"GET\"", "\"path\":\"/echo\"");
        verifyNoInteractions(factory);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class ClientConfiguration {
        @Bean
        RegistrationClientFactory registrationClientFactory() {
            return mock(RegistrationClientFactory.class);
        }
    }
}
