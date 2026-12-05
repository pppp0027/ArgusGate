package com.pppp.argusgate.core.config.nacos;

import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

import com.pppp.argusgate.core.config.GatewayConfiguration;
import com.pppp.argusgate.core.config.GatewayConfigStore;
import com.pppp.argusgate.core.registry.ServiceDiscoveryClient;
import com.pppp.argusgate.core.registry.UpstreamInstance;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import static org.assertj.core.api.Assertions.assertThat;

class NacosGatewayConfigurationTest {

    private static final String VALID = "{\"schemaVersion\":1,\"routes\":[{\"route-id\":\"remote\","
            + "\"path-pattern\":\"/api/**\",\"methods\":[\"GET\"],\"upstream-uri\":\"lb://demo-provider\","
            + "\"auth-policy\":\"NONE\"}],\"api-keys\":[]}";

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(GatewayConfiguration.class)
            .withPropertyValues("argusgate.server.port=0", "spring.main.web-application-type=none");

    private static ApplicationContextRunner enabledRunner(Class<?> fakeClients) {
        return new ApplicationContextRunner()
                .withUserConfiguration(fakeClients, GatewayConfiguration.class)
                .withPropertyValues("argusgate.server.port=0", "spring.main.web-application-type=none");
    }

    @Test
    void disabledModeCreatesNoNacosClientAndKeepsStaticConfiguration() {
        runner.withPropertyValues("argusgate.routes[0].route-id=static",
                        "argusgate.routes[0].path-pattern=/api/**",
                        "argusgate.routes[0].methods[0]=GET",
                        "argusgate.routes[0].upstream-uri=http://localhost:8082",
                        "argusgate.routes[0].auth-policy=NONE")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBeanProvider(NacosConfigClient.class).getIfAvailable()).isNull();
                    GatewayConfigStore store = context.getBean(GatewayConfigStore.class);
                    assertThat(store.current().origin().source()).isEqualTo("STATIC");
                    assertThat(store.current().origin().revision()).hasSize(64);
                });
    }

    @Test
    void disabledModeRejectsLbConfigurationAtStartupWithRouteAndService() {
        runner.withPropertyValues("argusgate.routes[0].route-id=demo",
                        "argusgate.routes[0].path-pattern=/api/**",
                        "argusgate.routes[0].methods[0]=GET",
                        "argusgate.routes[0].upstream-uri=lb://demo-provider",
                        "argusgate.routes[0].auth-policy=NONE")
                .run(context -> assertThat(context).hasFailed()
                        .getFailure().hasRootCauseMessage(
                                "argusgate.routes[0].upstream-uri requires service discovery routeId=demo service=demo-provider"));
    }

    @Test
    void enabledModeUsesRemoteConfigurationAndDoesNotBindYamlCandidate() {
        enabledRunner(FakeClients.class)
                .withPropertyValues(enabledProperties())
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    GatewayConfigStore store = context.getBean(GatewayConfigStore.class);
                    assertThat(store.current().version()).isEqualTo(1);
                    assertThat(store.current().origin().source()).isEqualTo("NACOS");
                    assertThat(store.current().routes().match("GET", "/api/item").route().routeId())
                            .isEqualTo("remote");
                });
    }

    @Test
    void enabledModeFailsStartupWhenRemoteReadFailsWithoutLeakingSdkDetails() {
        enabledRunner(FailingClient.class)
                .withPropertyValues(enabledProperties())
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(rootCause(context.getStartupFailure()).getMessage())
                            .doesNotContain("sdk-private-value");
                });
    }

    @Test
    void enabledModeRequiresCredentialsWithoutLeakingTheirValues() {
        enabledRunner(FakeClients.class)
                .withPropertyValues("argusgate.nacos.enabled=true",
                        "argusgate.nacos.server-addr=127.0.0.1:8848",
                        "argusgate.nacos.namespace=public",
                        "argusgate.nacos.username=",
                        "argusgate.nacos.password=test-only-private-password")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(getAllMessages(context.getStartupFailure()))
                            .contains("argusgate.nacos.username")
                            .doesNotContain("test-only-private-password");
                });
    }

    private static String[] enabledProperties() {
        return new String[] {
                "argusgate.nacos.enabled=true",
                "argusgate.nacos.server-addr=127.0.0.1:8848",
                "argusgate.nacos.namespace=public",
                "argusgate.nacos.username=nacos",
                "argusgate.nacos.password=test-only-password"
        };
    }

    private static Throwable rootCause(Throwable failure) {
        Throwable current = failure;
        while (current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    private static String getAllMessages(Throwable failure) {
        StringBuilder messages = new StringBuilder();
        Throwable current = failure;
        while (current != null) {
            messages.append(current.getMessage()).append('\n');
            current = current.getCause();
        }
        return messages.toString();
    }

    @Configuration(proxyBeanMethods = false)
    static class FakeClients {
        @Bean
        NacosConfigClient nacosConfigClient() {
            return new NacosConfigClient() {
                @Override
                public String readAndListen(Consumer<String> listener) {
                    return VALID;
                }

                @Override
                public boolean connected() {
                    return true;
                }

                @Override
                public void close() {
                }
            };
        }

        @Bean
        ServiceDiscoveryClient serviceDiscoveryClient() {
            return new ServiceDiscoveryClient() {
                @Override
                public void subscribe(String service, Consumer<List<UpstreamInstance>> listener) {
                }

                @Override
                public void unsubscribe(String service, Consumer<List<UpstreamInstance>> listener) {
                }

                @Override
                public List<UpstreamInstance> instances(String service) {
                    return List.of();
                }

                @Override
                public boolean connected() {
                    return true;
                }

                @Override
                public void close() {
                }
            };
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class FailingClient {
        @Bean
        NacosConfigClient nacosConfigClient() {
            return new NacosConfigClient() {
                @Override
                public String readAndListen(Consumer<String> listener) {
                    throw new IllegalStateException("sdk-private-value");
                }

                @Override
                public boolean connected() {
                    return false;
                }

                @Override
                public void close() {
                }
            };
        }

        @Bean
        ServiceDiscoveryClient serviceDiscoveryClient() {
            return new FakeClients().serviceDiscoveryClient();
        }
    }
}
