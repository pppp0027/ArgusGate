package com.pppp.argusgate.core.config;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Stream;

import com.pppp.argusgate.model.config.GatewayConfigCandidate;
import com.pppp.argusgate.model.config.GatewayConfigCapabilities;
import com.pppp.argusgate.model.config.GatewayConfigJsonCodec;
import com.pppp.argusgate.model.route.AuthPolicy;
import com.pppp.argusgate.model.route.Route;
import com.pppp.argusgate.model.route.UpstreamTarget;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.OriginTrackedMapPropertySource;
import org.springframework.boot.origin.OriginTrackedValue;
import org.springframework.boot.origin.TextResourceOrigin;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ByteArrayResource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class DubboConfigurationTest {
    private static final String DUBBO = "\"service\":\"rpc-provider\",\"interface\":\"com.example.EchoService\","
            + "\"method\":\"echo\",\"parameter-types\":[]";
    private static final String YAML_DUBBO = "service: rpc-provider\ninterface: com.example.EchoService\n"
            + "method: echo\nparameter-types: []\n";
    private static final GatewayConfigCapabilities ENABLED = new GatewayConfigCapabilities(true, false, true);
    private final GatewayConfigJsonCodec parser = new GatewayConfigJsonCodec();

    @Test
    void jsonAndYamlCompileIntoEquivalentTargetsIncludingExplicitEmptyParameterLists() throws Exception {
        var json = parser.parse(json("{" + DUBBO + "}"));
        var yaml = bindYaml(yaml(YAML_DUBBO));
        assertThat(yaml).isEqualTo(json);
        var snapshot = new GatewayConfigCompiler(Clock.systemUTC(), ENABLED).compile(yaml, 1);
        assertThat(snapshot.referencedServices()).containsExactly("rpc-provider");
        assertThat((UpstreamTarget.Dubbo) snapshot.routes().routes().get(0).target())
                .satisfies(target -> {
                    assertThat(target.group()).isEmpty();
                    assertThat(target.version()).isEmpty();
                    assertThat(target.idempotent()).isFalse();
                    assertThat(target.parameterTypes()).isEmpty();
                });
        assertThat(bindYaml(yaml(YAML_DUBBO.replace("[]", "[int, int]"))).routes().get(0).target())
                .isEqualTo(parser.parse(json("{" + DUBBO.replace("[]", "[\"int\",\"int\"]") + "}"))
                        .routes().get(0).target());
    }

    @Test
    void flattenedYamlRebuildsParameterListsAndSupportsAllOptionalFields() throws Exception {
        String yaml = "argusgate.routes[0].route-id: rpc\n"
                + "argusgate.routes[0].path-pattern: /rpc\n"
                + "argusgate.routes[0].methods[0]: POST\n"
                + "argusgate.routes[0].auth-policy: NONE\n"
                + "argusgate.routes[0].dubbo.service: rpc-provider\n"
                + "argusgate.routes[0].dubbo.interface: com.example.EchoService\n"
                + "argusgate.routes[0].dubbo.method: echo\n"
                + "argusgate.routes[0].dubbo.parameter-types[0]: java.lang.String\n"
                + "argusgate.routes[0].dubbo.group: demo\n"
                + "argusgate.routes[0].dubbo.version: 1.0\n"
                + "argusgate.routes[0].dubbo.idempotent: true\n";
        // Version is a string, including in flattened YAML.
        yaml = yaml.replace("version: 1.0", "version: '1.0'");
        var target = (UpstreamTarget.Dubbo) bindYaml(yaml).routes().get(0).target();
        assertThat(target.parameterTypes()).containsExactly("java.lang.String");
        assertThat(target.idempotent()).isTrue();
        assertThat(target.group()).isEqualTo("demo");
        assertThat(target.version()).isEqualTo("1.0");
        String invalid = yaml.replace("parameter-types[0]", "parameter-types[1]");
        assertThatIllegalArgumentException().isThrownBy(() -> bindYaml(invalid))
                .withMessageContaining("parameter-types");
    }

    @ParameterizedTest
    @MethodSource("invalidJsonDubbo")
    void rejectsInvalidJsonDubboObjects(String value) {
        assertThatIllegalArgumentException().isThrownBy(() -> parser.parse(json(value)))
                .withMessageContaining("$.routes[0]").withMessageNotContaining("private-test-value");
    }

    static Stream<String> invalidJsonDubbo() {
        return Stream.of("null", "[]", "{}", "true", "\"rpc\"",
                "{" + DUBBO.replace("\"service\":\"rpc-provider\",", "") + "}",
                "{" + DUBBO.replace("\"interface\":\"com.example.EchoService\",", "") + "}",
                "{" + DUBBO.replace("\"method\":\"echo\",", "") + "}",
                "{" + DUBBO.replace(",\"parameter-types\":[]", "") + "}",
                "{" + DUBBO.replace("[]", "null") + "}",
                "{" + DUBBO.replace("[]", "[null]") + "}",
                "{" + DUBBO.replace("[]", "[1]") + "}",
                "{" + DUBBO.replace("[]", "\"int\"") + "}",
                "{" + DUBBO + ",\"group\":null}", "{" + DUBBO + ",\"version\":null}",
                "{" + DUBBO + ",\"idempotent\":null}", "{" + DUBBO + ",\"idempotent\":\"true\"}",
                "{" + DUBBO + ",\"idempotent\":1}",
                "{" + DUBBO + ",\"parameter-types\":[]}",
                "{" + DUBBO.replace("parameter-types", "parameterTypes") + "}",
                "{" + DUBBO + ",\"extra\":\"private-test-value\"}",
                "{" + DUBBO.replace("echo", "$invoke") + "}",
                "{" + DUBBO.replace("com.example.EchoService", "invalid-interface") + "}",
                "{" + DUBBO.replace("[]", "[\"java.lang.Runtime\"]") + "}");
    }

    @ParameterizedTest
    @MethodSource("invalidYamlDubbo")
    void rejectsInvalidYamlShapesBeforeRelaxedBinding(String value) {
        assertThatIllegalArgumentException().isThrownBy(() -> validateRaw(yaml(value)))
                .withMessageContaining("argusgate.routes[0].dubbo").withMessageNotContaining("private-test-value");
    }

    static Stream<String> invalidYamlDubbo() {
        return Stream.of("{}", "null", "[]", "false", "private-test-value",
                YAML_DUBBO.replace("parameter-types: []\n", ""),
                YAML_DUBBO.replace("[]", "null"), YAML_DUBBO.replace("[]", "[null]"),
                YAML_DUBBO.replace("[]", "[1]"), YAML_DUBBO.replace("[]", "int"),
                YAML_DUBBO.replace("parameter-types", "parameterTypes"),
                YAML_DUBBO + "group: null\n", YAML_DUBBO + "version: null\n",
                YAML_DUBBO + "idempotent: null\n", YAML_DUBBO + "idempotent: 'true'\n",
                YAML_DUBBO + "idempotent: 1\n", YAML_DUBBO + "idempotent: yes\n",
                YAML_DUBBO + "extra: private-test-value\n", YAML_DUBBO + "method: echo\n");
    }

    @Test
    void rejectsBothTargetsNeitherTargetAndNonzeroStripPrefix() throws Exception {
        String json = json("{" + DUBBO + "}");
        assertThatIllegalArgumentException().isThrownBy(() -> parser.parse(json.replace("\"dubbo\":",
                "\"upstream-uri\":\"http://localhost\",\"dubbo\":"))).withMessageContaining("exactly one");
        assertThatIllegalArgumentException().isThrownBy(() -> parser.parse(json.replace(",\"dubbo\":{" + DUBBO + "}", "")))
                .withMessageContaining("exactly one");
        assertThatIllegalArgumentException().isThrownBy(() -> parser.parse(json.replace("\"dubbo\":",
                "\"strip-prefix\":1,\"dubbo\":"))).withMessageContaining("strip-prefix");
        assertThatIllegalArgumentException().isThrownBy(() -> bindYaml(yaml(YAML_DUBBO)
                .replace("      dubbo:", "      upstream-uri: http://localhost\n      dubbo:")))
                .withMessageContaining("exactly one");
        assertThatIllegalArgumentException().isThrownBy(() -> bindYaml(yaml(YAML_DUBBO)
                .replace("      dubbo:", "      strip-prefix: 1\n      dubbo:")))
                .withMessageContaining("strip-prefix");
        var properties = new GatewayProperties.RouteProperties();
        properties.setRouteId("rpc");
        properties.setPathPattern("/rpc");
        properties.setMethods(List.of("POST"));
        properties.setAuthPolicy("NONE");
        var gateway = new GatewayProperties();
        gateway.setRoutes(List.of(properties));
        assertThatIllegalArgumentException().isThrownBy(gateway::toCandidate).withMessageContaining("exactly one");
    }

    @Test
    void capabilityGatesApplyToStartupAndUpdatesWithoutChangingPublishedSnapshots() {
        var rpc = parser.parse(json("{" + DUBBO + "}"));
        var http = new GatewayConfigCandidate(List.of(new Route("http", "/", Set.of("GET"),
                URI.create("http://localhost"), 0, AuthPolicy.NONE)), List.of());
        for (var capability : List.of(new GatewayConfigCapabilities(false, false, true),
                new GatewayConfigCapabilities(true, false))) {
            assertThatIllegalArgumentException().isThrownBy(() -> new GatewayConfigCompiler(Clock.systemUTC(), capability)
                    .compile(rpc, 1)).withMessageContaining(".dubbo requires");
            var store = new GatewayConfigStore(http, Clock.systemUTC(), capability, null);
            var old = store.current();
            assertThatIllegalArgumentException().isThrownBy(() -> store.update(rpc));
            assertThat(store.current()).isSameAs(old);
        }
        var store = new GatewayConfigStore(rpc, Clock.systemUTC(), ENABLED, null);
        var old = store.current();
        var changed = parser.parse(json("{" + DUBBO.replace("echo", "add") + "}"));
        store.update(changed);
        assertThat(((UpstreamTarget.Dubbo) store.current().routes().routes().get(0).target()).method()).isEqualTo("add");
        assertThat(((UpstreamTarget.Dubbo) old.routes().routes().get(0).target()).method()).isEqualTo("echo");
        store.update(http);
        assertThat(store.current().referencedServices()).isEmpty();
        assertThat(store.current().version()).isEqualTo(3);
    }

    @ParameterizedTest
    @ValueSource(strings = {"service", "interface", "method", "parameter-types", "group", "version", "idempotent"})
    void staticRevisionIncludesEveryDubboTargetField(String field) {
        String base = DUBBO + ",\"group\":\"\",\"version\":\"\",\"idempotent\":false";
        String changed = switch (field) {
            case "service" -> base.replace("rpc-provider", "other-provider");
            case "interface" -> base.replace("EchoService", "OtherService");
            case "method" -> base.replace("echo", "add");
            case "parameter-types" -> base.replace("[]", "[\"int\"]");
            case "group" -> base.replace("\"group\":\"\"", "\"group\":\"g\"");
            case "version" -> base.replace("\"version\":\"\"", "\"version\":\"v\"");
            default -> base.replace("false", "true");
        };
        assertThat(GatewayConfigOrigin.staticConfig(parser.parse(json("{" + base + "}"))))
                .isNotEqualTo(GatewayConfigOrigin.staticConfig(parser.parse(json("{" + changed + "}"))));
    }

    @Test
    void startupPropertiesBindSeparatelyAndValidateAllBounds() {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource("dubbo", Map.of(
                "argusgate.dubbo.enabled", "false", "argusgate.dubbo.core-threads", "2",
                "argusgate.dubbo.max-threads", "4", "argusgate.dubbo.queue-capacity", "0",
                "argusgate.dubbo.max-references", "10", "argusgate.dubbo.connect-timeout", "5ms")));
        var bound = Binder.get(environment).bind("argusgate.dubbo", DubboProperties.class).get();
        bound.validate();
        assertThat(bound.getEnabled()).isFalse();
        assertThat(bound.isEnabled()).isFalse();
        assertThat(bound.getConnectTimeout()).isEqualTo(Duration.ofMillis(5));
        var defaults = new DubboProperties();
        defaults.validate();
        assertThat(defaults.isEnabled()).isTrue();
        assertThat(defaults.getCoreThreads()).isEqualTo(8);
        assertThat(defaults.getMaxThreads()).isEqualTo(32);
        assertThat(defaults.getQueueCapacity()).isEqualTo(128);
        assertThat(defaults.getMaxReferences()).isEqualTo(256);
        assertThat(defaults.getConnectTimeout()).isEqualTo(Duration.ofSeconds(2));
    }

    @ParameterizedTest
    @MethodSource("invalidStartupProperties")
    void rejectsOutOfRangeStartupProperties(Consumer<DubboProperties> mutation) {
        var properties = new DubboProperties();
        mutation.accept(properties);
        assertThatIllegalArgumentException().isThrownBy(properties::validate).withMessageContaining("argusgate.dubbo.");
    }

    static Stream<Consumer<DubboProperties>> invalidStartupProperties() {
        return Stream.of(p -> p.setCoreThreads(0), p -> p.setCoreThreads(257),
                p -> p.setMaxThreads(7), p -> p.setMaxThreads(513),
                p -> p.setQueueCapacity(-1), p -> p.setQueueCapacity(10001),
                p -> p.setMaxReferences(0), p -> p.setMaxReferences(10001),
                p -> p.setConnectTimeout(null), p -> p.setConnectTimeout(Duration.ZERO),
                p -> p.setConnectTimeout(Duration.ofNanos(999999)),
                p -> p.setConnectTimeout(Duration.ofSeconds(31)),
                p -> p.setConnectTimeout(Duration.ofSeconds(Long.MAX_VALUE)));
    }

    private static String json(String dubbo) {
        return "{\"schemaVersion\":1,\"routes\":[{\"route-id\":\"rpc\",\"path-pattern\":\"/rpc\","
                + "\"methods\":[\"POST\"],\"auth-policy\":\"NONE\",\"dubbo\":" + dubbo + "}],\"api-keys\":[]}";
    }

    private static String yaml(String dubbo) {
        String value = dubbo.contains("\n") ? "\n        " + dubbo.stripTrailing().replace("\n", "\n        ") : " " + dubbo;
        return "argusgate:\n  routes:\n    - route-id: rpc\n      path-pattern: /rpc\n"
                + "      methods: [POST]\n      auth-policy: NONE\n      dubbo:" + value + "\n";
    }

    private static GatewayConfigCandidate bindYaml(String yaml) throws Exception {
        var environment = GatewayRouteYamlValidatorTest.yamlEnvironment(yaml);
        GatewayRouteYamlValidator.validate(environment);
        return Binder.get(environment).bind("argusgate", GatewayProperties.class).get().toCandidate();
    }

    private static void validateRaw(String yaml) {
        var resource = new ByteArrayResource(yaml.getBytes(StandardCharsets.UTF_8)) {
            @Override public String getFilename() { return "routes.yml"; }
        };
        var origin = new TextResourceOrigin(resource, new TextResourceOrigin.Location(0, 0));
        var environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new OriginTrackedMapPropertySource("raw", Map.of(
                "argusgate.routes[0].route-id", OriginTrackedValue.of("rpc", origin))));
        GatewayRouteYamlValidator.validate(environment);
    }
}
