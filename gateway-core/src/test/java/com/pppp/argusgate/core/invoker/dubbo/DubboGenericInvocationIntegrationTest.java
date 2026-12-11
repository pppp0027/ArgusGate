package com.pppp.argusgate.core.invoker.dubbo;

import java.net.ServerSocket;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pppp.argusgate.core.error.GatewayErrorCode;
import com.pppp.argusgate.core.invoker.AttemptTiming;
import com.pppp.argusgate.core.invoker.UpstreamCallException;
import com.pppp.argusgate.core.request.GatewayResponse;
import com.pppp.argusgate.model.auth.ApiKeyIdentity;
import com.pppp.argusgate.model.route.UpstreamTarget;
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.config.ProtocolConfig;
import org.apache.dubbo.config.RegistryConfig;
import org.apache.dubbo.config.ServiceConfig;
import org.apache.dubbo.rpc.RpcContext;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Provider contract exists only in test sources; consumer config uses its name and the remote port. */
class DubboGenericInvocationIntegrationTest {
    private static FrameworkModel framework;
    private static ServiceConfig<FixtureService> provider;
    private static DubboReferenceCache references;
    private static DubboCallExecutor workers;
    private static DubboUpstreamInvoker invoker;
    private static int port;
    private static final Duration NORMAL_TIMEOUT = Duration.ofSeconds(5);
    private static final ObjectMapper JSON = new ObjectMapper();

    @BeforeAll static void startProvider() throws Exception {
        framework = new FrameworkModel();
        var application = framework.newApplication();
        var config = new ApplicationConfig("argusgate-dubbo-test-provider");
        config.setQosEnable(false);
        application.getApplicationConfigManager().setApplication(config);
        ProtocolConfig protocol = new ProtocolConfig(application, "dubbo", -1);
        protocol.setHost("127.0.0.1");
        protocol.setThreads(4);
        protocol.setIothreads(1);
        provider = new ServiceConfig<>(application.getDefaultModule());
        provider.setInterface(FixtureService.class);
        provider.setRef(new FixtureServiceImpl());
        provider.setRegistry(new RegistryConfig(RegistryConfig.NO_AVAILABLE));
        provider.setProtocol(protocol);
        provider.setScope("remote");
        provider.setRetries(0);
        provider.export();
        port = provider.getExportedUrls().stream().filter(url -> url.getProtocol().equals("dubbo"))
                .findFirst().orElseThrow().getPort();
        assertThat(port).isPositive();
        workers = DubboCallExecutorTest.executor(16);
        references = new DubboReferenceCache(32, Duration.ofMillis(300));
        invoker = DubboUpstreamInvokerTest.invoker(workers, references);
        // Warm only the network/model bootstrap; each tested signature still owns its own Reference.
        assertThat(invoke("echo", List.of("java.lang.String"), "[\"warmup\"]", NORMAL_TIMEOUT).status()).isEqualTo(200);
    }

    @AfterAll static void stopProvider() {
        if (workers != null) { workers.close(); }
        if (references != null) { references.close(); }
        if (provider != null) { provider.unexport(); }
        if (framework != null) { framework.destroy(); }
    }

    @Test void remoteEchoAndPrimitiveAddSucceed() throws Exception {
        assertThat(JSON.readTree(invoke("echo", List.of("java.lang.String"), "[\"hello\"]", NORMAL_TIMEOUT).body()).asText())
                .isEqualTo("echo:hello");
        assertThat(JSON.readTree(invoke("add", List.of("int", "int"), "[20,22]", NORMAL_TIMEOUT).body()).asInt()).isEqualTo(42);
    }

    @Test void businessExceptionIsSafeAndNotRetryable() {
        assertThatThrownBy(() -> invoke("fail", List.of(), "[]", NORMAL_TIMEOUT))
                .hasCauseInstanceOf(UpstreamCallException.class).satisfies(failure -> {
                    var safe = (UpstreamCallException) failure.getCause();
                    assertThat(safe.code()).isEqualTo(GatewayErrorCode.BAD_GATEWAY);
                    assertThat(safe.retryable()).isFalse();
                    assertThat(safe.getCause()).isNull();
                    assertThat(safe.getMessage()).doesNotContain("provider-secret");
                });
    }

    @Test void missingMethodIsNotRetryable() {
        assertThatThrownBy(() -> invoke("missingMethod", List.of(), "[]", NORMAL_TIMEOUT))
                .hasCauseInstanceOf(UpstreamCallException.class).satisfies(failure -> {
                    var safe = (UpstreamCallException) failure.getCause();
                    assertThat(safe.code()).isEqualTo(GatewayErrorCode.BAD_GATEWAY);
                    assertThat(safe.retryable()).isFalse();
                });
    }

    @Test void missingInterfaceIsSafeAndNotRetryable() {
        var target = new UpstreamTarget.Dubbo("demo", "com.example.MissingService", "echo", List.of(), "", "", false);
        var context = DubboUpstreamInvokerTest.context(target, "[]");
        assertThatThrownBy(() -> invoker.prepare(context).invoke(DubboUpstreamInvokerTest.resolved(port),
                timing(NORMAL_TIMEOUT), () -> true).get(8, TimeUnit.SECONDS))
                .hasCauseInstanceOf(UpstreamCallException.class).satisfies(failure -> {
                    assertThat(((UpstreamCallException) failure.getCause()).retryable()).isFalse();
                });
    }

    @Test void providerTimeoutIsRetryableAndLateResultIsDiscarded() {
        assertThatThrownBy(() -> invoke("delay", List.of("long"), "[300]", Duration.ofMillis(80)))
                .hasCauseInstanceOf(UpstreamCallException.class).satisfies(failure -> {
                    var safe = (UpstreamCallException) failure.getCause();
                    assertThat(safe.code()).isEqualTo(GatewayErrorCode.GATEWAY_TIMEOUT);
                    assertThat(safe.retryable()).isTrue();
                });
    }

    @Test void nullVoidMapAndListBecomeJson() throws Exception {
        assertThat(JSON.readTree(invoke("nothing", List.of(), "[]", NORMAL_TIMEOUT).body()).isNull()).isTrue();
        assertThat(JSON.readTree(invoke("voidCall", List.of(), "[]", NORMAL_TIMEOUT).body()).isNull()).isTrue();
        assertThat(JSON.readTree(invoke("values", List.of(), "[]", NORMAL_TIMEOUT).body()).path("items").get(1).asInt())
                .isEqualTo(2);
        assertThat(JSON.readTree(invoke("list", List.of(), "[]", NORMAL_TIMEOUT).body()).size()).isEqualTo(2);
    }

    @Test void oversizedResponseFailsWithoutWritingItToClient() {
        assertThatThrownBy(() -> invoke("large", List.of(), "[]", NORMAL_TIMEOUT))
                .hasCauseInstanceOf(UpstreamCallException.class).satisfies(failure -> {
                    var safe = (UpstreamCallException) failure.getCause();
                    assertThat(safe.code()).isEqualTo(GatewayErrorCode.BAD_GATEWAY);
                    assertThat(safe.downstreamFailure()).isFalse();
                    assertThat(safe.retryable()).isFalse();
                });
    }

    @Test void trustedAttachmentsCrossNetworkAndPublicCallsHaveNoIdentity() throws Exception {
        var target = target("attachments", List.of());
        var authenticated = DubboUpstreamInvokerTest.context(target, "[]");
        authenticated.identity(new ApiKeyIdentity("trusted-key", "trusted-owner"));
        var response = invoker.prepare(authenticated).invoke(DubboUpstreamInvokerTest.resolved(port),
                timing(NORMAL_TIMEOUT), () -> true).get(8, TimeUnit.SECONDS);
        var values = JSON.readTree(response.body());
        assertThat(values.path("traceId").asText()).isEqualTo("trace");
        assertThat(values.path("apiKeyId").asText()).isEqualTo("trusted-key");
        assertThat(values.path("owner").asText()).isEqualTo("trusted-owner");
        var publicValues = JSON.readTree(invoke("attachments", List.of(), "[]", NORMAL_TIMEOUT).body());
        assertThat(publicValues.path("apiKeyId").isNull()).isTrue();
        assertThat(publicValues.path("owner").isNull()).isTrue();
    }

    @Test void unreachableProviderIsRetryableConnectionFailure() throws Exception {
        int unusedPort;
        try (ServerSocket socket = new ServerSocket(0)) { unusedPort = socket.getLocalPort(); }
        var context = DubboUpstreamInvokerTest.context(target("echo", List.of("java.lang.String")), "[\"hello\"]");
        assertThatThrownBy(() -> invoker.prepare(context).invoke(DubboUpstreamInvokerTest.resolved(unusedPort),
                timing(NORMAL_TIMEOUT), () -> true).get(8, TimeUnit.SECONDS))
                .hasCauseInstanceOf(UpstreamCallException.class).satisfies(failure -> {
                    var safe = (UpstreamCallException) failure.getCause();
                    assertThat(safe.code()).isEqualTo(GatewayErrorCode.BAD_GATEWAY);
                    assertThat(safe.retryable()).isTrue();
                });
    }

    private static GatewayResponse invoke(String method, List<String> types, String body, Duration timeout) throws Exception {
        return invoker.prepare(DubboUpstreamInvokerTest.context(target(method, types), body))
                .invoke(DubboUpstreamInvokerTest.resolved(port), timing(timeout), () -> true).get(8, TimeUnit.SECONDS);
    }
    private static AttemptTiming timing(Duration timeout) {
        return new AttemptTiming(timeout, timeout);
    }
    private static UpstreamTarget.Dubbo target(String method, List<String> types) {
        return new UpstreamTarget.Dubbo("demo", FixtureService.class.getName(), method, types, "", "", true);
    }

    public interface FixtureService {
        String echo(String value);
        int add(int left, int right);
        String fail();
        String delay(long millis);
        Object nothing();
        void voidCall();
        Map<String, Object> values();
        List<Integer> list();
        String large();
        Map<String, Object> attachments();
    }
    public static class FixtureServiceImpl implements FixtureService {
        public String echo(String value) { return "echo:" + value; }
        public int add(int left, int right) { return left + right; }
        public String fail() { throw new IllegalStateException("provider-secret"); }
        public String delay(long millis) {
            try { Thread.sleep(millis); } catch (InterruptedException failure) { Thread.currentThread().interrupt(); }
            return "late";
        }
        public Object nothing() { return null; }
        public void voidCall() { }
        public Map<String, Object> values() { return Map.of("items", List.of(1, 2)); }
        public List<Integer> list() { return List.of(1, 2); }
        public String large() { return "x".repeat(1024 * 1024); }
        public Map<String, Object> attachments() {
            Map<String, Object> values = new LinkedHashMap<>();
            for (String key : List.of("traceId", "apiKeyId", "owner")) {
                values.put(key, RpcContext.getServerAttachment().getAttachment(key));
            }
            return values;
        }
    }
}
