package com.pppp.argusgate.core.config.nacos;

import java.time.Clock;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import com.pppp.argusgate.core.config.GatewayConfigJsonParser;
import com.pppp.argusgate.core.config.GatewayConfigOrigin;
import com.pppp.argusgate.core.config.GatewayConfigStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Timeout(15)
class NacosConfigSourceTest {

    private static final String A = content("a");
    private static final String B = content("b");

    @Test
    void bootstrapUsesRemoteReadAndBuffersNotificationsUntilVersionOneExists() {
        FakeClient client = new FakeClient(A);
        client.onRead = listener -> listener.accept(B);
        NacosConfigSource source = new NacosConfigSource(client, new GatewayConfigJsonParser());
        GatewayConfigStore store = source.bootstrap(Clock.systemUTC());
        assertThat(store.current().version()).isEqualTo(1);
        assertThat(store.current().origin().revision()).isEqualTo(GatewayConfigOrigin.digest(A));
        CountDownLatch published = new CountDownLatch(1);
        store.onPublish(snapshot -> {
            if (snapshot.version() == 2) {
                published.countDown();
            }
        });
        source.activate();
        await(published);
        assertThat(store.current().routes().match("GET", "/api/item").route().routeId()).isEqualTo("b");
        assertThat(store.current().origin().revision()).isEqualTo(GatewayConfigOrigin.digest(B));
        source.close();
        assertThat(client.closed).isTrue();
    }

    @Test
    void rateLimitPolicyBootstrapsOnlyWhenRedisCapabilityIsEnabled() {
        String limited = limitedContent("a");
        FakeClient enabledClient = new FakeClient(limited);
        NacosConfigSource enabled = new NacosConfigSource(enabledClient, new GatewayConfigJsonParser());
        GatewayConfigStore store = enabled.bootstrap(Clock.systemUTC(), true);
        assertThat(store.current().routes().match("GET", "/api/item").route().rateLimitPolicy().capacity())
                .isEqualTo(5);
        enabled.close();

        FakeClient disabledClient = new FakeClient(limited);
        NacosConfigSource disabled = new NacosConfigSource(disabledClient, new GatewayConfigJsonParser());
        assertThatThrownBy(() -> disabled.bootstrap(Clock.systemUTC(), false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("requires Redis rate limiting")
                .hasMessageContaining("routeId=a");
        assertThat(disabledClient.closed).isTrue();
    }

    @Test
    void dubboBootstrapAndLaterUpdatesUseTheSameExplicitCapabilities() {
        String dubbo = A.replace("\"upstream-uri\":\"http://localhost:8082\"",
                "\"dubbo\":{\"service\":\"rpc-provider\",\"interface\":\"com.example.EchoService\","
                        + "\"method\":\"echo\",\"parameter-types\":[]}");
        FakeClient enabledClient = new FakeClient(dubbo);
        try (NacosConfigSource enabled = new NacosConfigSource(enabledClient, new GatewayConfigJsonParser())) {
            var store = enabled.bootstrap(Clock.systemUTC(), false, true);
            assertThat(store.current().referencedServices()).containsExactly("rpc-provider");
            var initial = store.current();
            enabled.activate();
            enabledClient.listener.accept(dubbo.replace("\"method\":\"echo\"", "\"method\":\"add\""));
            awaitVersion(store, 2);
            assertThat(((com.pppp.argusgate.model.route.UpstreamTarget.Dubbo)
                    store.current().routes().routes().get(0).target()).method()).isEqualTo("add");
            assertThat(((com.pppp.argusgate.model.route.UpstreamTarget.Dubbo)
                    initial.routes().routes().get(0).target()).method()).isEqualTo("echo");
        }
        FakeClient disabledClient = new FakeClient(dubbo);
        try (NacosConfigSource disabled = new NacosConfigSource(disabledClient, new GatewayConfigJsonParser())) {
            assertThatThrownBy(() -> disabled.bootstrap(Clock.systemUTC(), false))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("requires Dubbo infrastructure");
        }
        assertThat(disabledClient.closed).isTrue();
        var updateClient = new FakeClient(A);
        try (var source = new NacosConfigSource(updateClient, new GatewayConfigJsonParser())) {
            var store = source.bootstrap(Clock.systemUTC(), false, false);
            var initial = store.current();
            var rejected = new CountDownLatch(1);
            store.onUpdate((origin, success) -> { if (!success) { rejected.countDown(); } });
            source.activate();
            updateClient.listener.accept(dubbo);
            await(rejected);
            assertThat(store.current()).isSameAs(initial);
            assertThat(store.current().version()).isEqualTo(1);
        }
    }

    @Test
    void explicitDiscoveryCapabilityCannotBeBypassedByNacosBootstrap() {
        String dubbo = A.replace("\"upstream-uri\":\"http://localhost:8082\"",
                "\"dubbo\":{\"service\":\"rpc-provider\",\"interface\":\"com.example.EchoService\","
                        + "\"method\":\"echo\",\"parameter-types\":[]}");
        var client = new FakeClient(dubbo);
        try (var source = new NacosConfigSource(client, new GatewayConfigJsonParser())) {
            assertThatThrownBy(() -> source.bootstrap(Clock.systemUTC(),
                    new com.pppp.argusgate.core.config.GatewayConfigCapabilities(false, false, true)))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("requires service discovery");
        }
    }

    @Test
    void initialRemoteFailureFailsBootstrapAndReleasesClient() {
        FakeClient client = new FakeClient(A);
        client.failRead = true;
        NacosConfigSource source = new NacosConfigSource(client, new GatewayConfigJsonParser());
        assertThatIllegalStateException().isThrownBy(() -> source.bootstrap(Clock.systemUTC()))
                .withMessageNotContaining("sdk secret");
        assertThat(client.closed).isTrue();
    }

    @Test
    void invalidRemoteContentFailsBootstrapWithoutEchoingContent() {
        FakeClient client = new FakeClient("{\"schemaVersion\":1,\"private\":\"private-value\",\"routes\":[],\"api-keys\":[]}");
        NacosConfigSource source = new NacosConfigSource(client, new GatewayConfigJsonParser());
        assertThatThrownBy(() -> source.bootstrap(Clock.systemUTC()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("$")
                .hasMessageNotContaining("private-value")
                .hasMessageNotContaining("private");
        assertThat(client.closed).isTrue();
    }

    @Test
    void closeBeforeActivateDropsBufferedContentAndIsIdempotent() {
        FakeClient client = new FakeClient(A);
        client.onRead = listener -> listener.accept(B);
        NacosConfigSource source = new NacosConfigSource(client, new GatewayConfigJsonParser());
        GatewayConfigStore store = source.bootstrap(Clock.systemUTC());
        source.close();
        source.close();
        assertThatIllegalStateException().isThrownBy(source::activate);
        assertThat(store.current().version()).isEqualTo(1);
        assertThat(store.current().routes().match("GET", "/api/item").route().routeId()).isEqualTo("a");
        assertThat(client.closed).isTrue();
    }

    @Test
    void afterCloseLateListenerNotificationCannotPublish() {
        FakeClient client = new FakeClient(A);
        NacosConfigSource source = new NacosConfigSource(client, new GatewayConfigJsonParser());
        GatewayConfigStore store = source.bootstrap(Clock.systemUTC());
        source.activate();
        Consumer<String> late = client.listener;
        source.close();
        late.accept(B);
        assertThat(client.closed).isTrue();
        assertThat(store.current().version()).isEqualTo(1);
        assertThat(store.current().routes().match("GET", "/api/item").route().routeId()).isEqualTo("a");
    }

    @Test
    void disconnectKeepsTheLastConfigurationAndReconnectDeliversTheLatestOne() {
        FakeClient client = new FakeClient(A);
        NacosConfigSource source = new NacosConfigSource(client, new GatewayConfigJsonParser());
        GatewayConfigStore store = source.bootstrap(Clock.systemUTC());
        source.activate();

        client.connected = false;
        source.checkConnection();
        assertThat(store.current().version()).isEqualTo(1);
        assertThat(store.current().routes().match("GET", "/api/item").route().routeId()).isEqualTo("a");

        client.connected = true;
        source.checkConnection();
        client.listener.accept(B);
        awaitVersion(store, 2);
        assertThat(store.current().routes().match("GET", "/api/item").route().routeId()).isEqualTo("b");
        source.close();
    }

    @Test
    void reportsConnectionStateChangesWithoutRepeatingTheSameState() {
        FakeClient client = new FakeClient(A);
        NacosConfigSource source = new NacosConfigSource(client, new GatewayConfigJsonParser());
        source.bootstrap(Clock.systemUTC());
        source.activate();
        ch.qos.logback.classic.Logger logger = (ch.qos.logback.classic.Logger)
                org.slf4j.LoggerFactory.getLogger(NacosConfigSource.class);
        var logs = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        logs.start();
        logger.addAppender(logs);
        try {
            client.connected = false;
            source.checkConnection();
            source.checkConnection();
            client.connected = true;
            source.checkConnection();
            assertThat(logs.list.stream().map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                    .filter(message -> message.startsWith("nacos config connection="))).hasSize(2);
        } finally {
            logger.detachAppender(logs);
            logs.stop();
            source.close();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError(exception);
        }
    }

    private static void awaitVersion(GatewayConfigStore store, long version) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (store.current().version() < version && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertThat(store.current().version()).isEqualTo(version);
    }

    private static String content(String id) {
        return "{\"schemaVersion\":1,\"routes\":[{\"route-id\":\"" + id + "\",\"path-pattern\":\"/api/**\","
                + "\"methods\":[\"GET\"],\"upstream-uri\":\"http://localhost:8082\",\"auth-policy\":\"NONE\"}],\"api-keys\":[]}";
    }

    private static String limitedContent(String id) {
        return "{\"schemaVersion\":1,\"routes\":[{\"route-id\":\"" + id + "\",\"path-pattern\":\"/api/**\","
                + "\"methods\":[\"GET\"],\"upstream-uri\":\"http://localhost:8082\",\"auth-policy\":\"NONE\","
                + "\"rate-limit\":{\"capacity\":5,\"refill-tokens\":1,\"refill-period-ms\":10000,"
                + "\"dimension\":\"ROUTE\"}}],\"api-keys\":[]}";
    }

    private static final class FakeClient implements NacosConfigClient {
        private final String content;
        private Consumer<String> listener;
        private Consumer<Consumer<String>> onRead;
        private boolean failRead;
        private boolean closed;
        private boolean connected = true;

        private FakeClient(String content) {
            this.content = content;
        }

        @Override
        public String readAndListen(Consumer<String> listener) {
            this.listener = listener;
            if (onRead != null) {
                onRead.accept(listener);
            }
            if (failRead) {
                throw new IllegalStateException("sdk secret");
            }
            return content;
        }

        @Override
        public boolean connected() {
            return connected;
        }

        @Override
        public void close() {
            closed = true;
        }
    }
}
