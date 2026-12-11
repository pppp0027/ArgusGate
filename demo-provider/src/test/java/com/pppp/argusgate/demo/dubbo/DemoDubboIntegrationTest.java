package com.pppp.argusgate.demo.dubbo;

import com.pppp.argusgate.demo.DemoProviderApplication;
import com.pppp.argusgate.sdk.registration.RegistrationClient;
import com.pppp.argusgate.sdk.registration.RegistrationClientFactory;
import com.pppp.argusgate.sdk.registration.ServiceEndpoint;
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.config.ReferenceConfig;
import org.apache.dubbo.config.RegistryConfig;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.rpc.service.GenericException;
import org.apache.dubbo.rpc.service.GenericService;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ConfigurableApplicationContext;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class DemoDubboIntegrationTest {

    @Test
    void disabledByDefaultDoesNotCreateDubboLifecycle() {
        new ApplicationContextRunner().withUserConfiguration(DemoDubboConfiguration.class, DemoEchoServiceImpl.class)
                .run(context -> assertThat(context).hasNotFailed()
                        .doesNotHaveBean(DemoDubboLifecycle.class).doesNotHaveBean(DemoEchoServiceImpl.class));
    }

    @Test
    void sdkRegistersBothActualEndpointsWithOneClientAndDeregistersBeforeUnexport() throws Exception {
        int dubboPort = availablePort();
        RecordingClient client = new RecordingClient(dubboPort);
        AtomicInteger creations = new AtomicInteger();
        RegistrationClientFactory factory = () -> {
            creations.incrementAndGet();
            return client;
        };
        try (ConfigurableApplicationContext context = start(factory, dubboPort,
                "--argusgate.demo.http.service-name=custom-http",
                "--argusgate.demo.dubbo.service-name=custom-dubbo",
                "--argusgate.sdk.registration.group=ARGUSGATE",
                "--argusgate.sdk.registration.weight=5")) {
            assertThat(context.getBean(DemoDubboLifecycle.class).isRunning()).isTrue();
            assertThat(creations).hasValue(1);
            assertThat(client.registered).hasSize(2);
            ServiceEndpoint dubbo = client.registered.get(0);
            ServiceEndpoint http = client.registered.get(1);
            assertThat(dubbo.service()).isEqualTo("custom-dubbo");
            assertThat(dubbo.port()).isEqualTo(dubboPort);
            assertThat(dubbo.metadata()).containsEntry("scheme", "dubbo");
            assertThat(http.service()).isEqualTo("custom-http");
            assertThat(http.port()).isEqualTo(context.getEnvironment().getRequiredProperty("local.server.port", Integer.class));
            assertThat(http.metadata()).containsEntry("scheme", "http");
            for (ServiceEndpoint endpoint : client.registered) {
                assertThat(endpoint.group()).isEqualTo("ARGUSGATE");
                assertThat(endpoint.ip()).isEqualTo("127.0.0.1");
                assertThat(endpoint.weight()).isEqualTo(5);
                assertThat(endpoint.metadata()).containsEntry("argusgate.sdk.version", "1");
            }
            assertThat(client.events).containsExactly("register:custom-dubbo", "register:custom-http");
            invokeGenericService(dubboPort);
        }
        assertThat(client.events).containsExactly("register:custom-dubbo", "register:custom-http",
                "deregister:custom-http", "deregister:custom-dubbo", "close");
        assertThat(client.cleanupWhileExported).containsExactly(true, true, true);
        assertPortClosed(dubboPort);
    }

    @Test
    void dubboEnabledWithDisabledSdkFailsBeforeCreatingClient() throws Exception {
        RegistrationClientFactory factory = mock(RegistrationClientFactory.class);
        assertThatThrownBy(() -> start(factory, availablePort(), "--argusgate.sdk.enabled=false"))
                .hasStackTraceContaining("requires argusgate.sdk.enabled=true");
        verifyNoInteractions(factory);
    }

    @Test
    void exportFailureDoesNotCreateRegistrationClient() throws Exception {
        RegistrationClientFactory factory = mock(RegistrationClientFactory.class);
        try (ServerSocket occupied = new ServerSocket(0)) {
            assertThatThrownBy(() -> start(factory, occupied.getLocalPort()))
                    .hasStackTraceContaining("Demo Dubbo startup failed; resources released");
        }
        verifyNoInteractions(factory);
    }

    @Test
    void readyRegistrationFailureAlsoReleasesRealDubboExport() throws Exception {
        int dubboPort = availablePort();
        RecordingClient client = new RecordingClient(dubboPort);
        client.failRegistration = true;
        assertThatThrownBy(() -> start(() -> client, dubboPort))
                .hasStackTraceContaining("registration");
        assertThat(client.registered).hasSize(1);
        assertThat(client.events).containsExactly("register:demo-dubbo-provider",
                "deregister:demo-dubbo-provider", "close");
        assertPortClosed(dubboPort);
    }

    private static ConfigurableApplicationContext start(RegistrationClientFactory factory, int dubboPort,
                                                        String... overrides) {
        SpringApplication application = new SpringApplication(DemoProviderApplication.class);
        application.setRegisterShutdownHook(false);
        application.addInitializers(context -> context.getBeanFactory()
                .registerSingleton("testRegistrationClientFactory", factory));
        List<String> args = new ArrayList<>(List.of("--server.port=0", "--spring.main.banner-mode=off",
                "--logging.level.root=ERROR", "--argusgate.sdk.enabled=true",
                "--argusgate.sdk.nacos.server-addr=127.0.0.1:8848", "--argusgate.sdk.nacos.namespace=public",
                "--argusgate.sdk.nacos.username=test-user", "--argusgate.sdk.nacos.password=test-password",
                "--argusgate.sdk.registration.ip=127.0.0.1", "--argusgate.demo.dubbo.enabled=true",
                "--argusgate.demo.dubbo.port=" + dubboPort));
        // Replace default arguments so Spring receives only one value per command-line option.
        for (String override : overrides) {
            String key = override.substring(0, override.indexOf('='));
            args.removeIf(argument -> argument.startsWith(key + "="));
            args.add(override);
        }
        return application.run(args.toArray(String[]::new));
    }

    private static int availablePort() throws IOException {
        // The SDK requires the actual configured port; it does not backfill a random export port.
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static boolean portOpen(int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 500);
            return true;
        } catch (IOException ignored) {
            return false;
        }
    }

    private static final class RecordingClient implements RegistrationClient {
        private final int dubboPort;
        private final List<ServiceEndpoint> registered = new ArrayList<>();
        private final List<String> events = new ArrayList<>();
        private final List<Boolean> cleanupWhileExported = new ArrayList<>();
        private boolean failRegistration;

        private RecordingClient(int dubboPort) {
            this.dubboPort = dubboPort;
        }

        @Override
        public void register(List<ServiceEndpoint> endpoints) {
            assertThat(portOpen(dubboPort)).isTrue();
            assertThat(endpoints).hasSize(1);
            registered.addAll(endpoints);
            events.add("register:" + endpoints.get(0).service());
            if (failRegistration) {
                throw new IllegalStateException("unsafe registration details");
            }
        }

        @Override
        public void deregister(List<ServiceEndpoint> endpoints) {
            assertThat(endpoints).hasSize(1);
            cleanupWhileExported.add(portOpen(dubboPort));
            events.add("deregister:" + endpoints.get(0).service());
        }

        @Override
        public void close() {
            cleanupWhileExported.add(portOpen(dubboPort));
            events.add("close");
        }
    }

    private static void invokeGenericService(int port) {
        FrameworkModel framework = new FrameworkModel();
        ReferenceConfig<GenericService> reference = new ReferenceConfig<>(framework.newApplication().getDefaultModule());
        try {
            ApplicationConfig application = new ApplicationConfig("demo-generic-test");
            application.setQosEnable(false);
            reference.setApplication(application);
            reference.setRegistry(new RegistryConfig(RegistryConfig.NO_AVAILABLE));
            reference.setInterface(DemoEchoService.class.getName());
            reference.setGeneric("true");
            reference.setUrl("dubbo://127.0.0.1:" + port + "/" + DemoEchoService.class.getName());
            reference.setInjvm(false);
            reference.setCluster("failfast");
            reference.setRetries(0);
            reference.setTimeout(2000);
            GenericService generic = reference.get();
            assertThat(generic.$invoke("echo", new String[]{"java.lang.String"}, new Object[]{"hello"}))
                    .isEqualTo("echo:hello");
            assertThat(generic.$invoke("add", new String[]{"int", "int"}, new Object[]{2, 3})).isEqualTo(5);
            assertThat(generic.$invoke("delay", new String[]{"long"}, new Object[]{0L})).isEqualTo(0L);
            assertThatExceptionOfType(GenericException.class)
                    .isThrownBy(() -> generic.$invoke("fail", new String[0], new Object[0]));
        } finally {
            reference.destroy();
            framework.destroy();
        }
    }

    private static void assertPortClosed(int port) {
        assertThat(portOpen(port)).isFalse();
    }
}
