package com.pppp.argusgate.model.route;

import java.net.URI;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class UpstreamTargetTest {

    @Test
    void dubboTargetCopiesTheAllowlistAndDoesNotInventAnHttpUri() {
        var types = new java.util.ArrayList<>(java.util.List.of("java.lang.String", "com.example.Payload"));
        var target = new UpstreamTarget.Dubbo("demo", "com.example.EchoService", "echo", types, "", "", false);
        types.clear();
        assertThat(target.parameterTypes()).containsExactly("java.lang.String", "com.example.Payload");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> target.parameterTypes().clear())
                .isInstanceOf(UnsupportedOperationException.class);
        org.assertj.core.api.Assertions.assertThatIllegalStateException().isThrownBy(target::uri)
                .withMessage("Dubbo target has no HTTP URI");
        assertThatIllegalArgumentException().isThrownBy(() -> new Route("rpc", "/rpc/**",
                java.util.Set.of("POST"), target, 1, AuthPolicy.NONE)).withMessageContaining("strip-prefix");
    }

    @ParameterizedTest
    @ValueSource(strings = {"boolean", "java.lang.Boolean", "byte", "java.lang.Byte", "short", "java.lang.Short",
            "int", "java.lang.Integer", "long", "java.lang.Long", "float", "java.lang.Float", "double",
            "java.lang.Double", "java.math.BigDecimal", "java.lang.String", "java.util.List", "java.util.Map",
            "com.example.DoesNotExist", "com.example.Outer$Inner"})
    void acceptsSupportedTypesWithoutLoadingBusinessClasses(String type) {
        assertThat(new UpstreamTarget.Dubbo("demo", "com.example.EchoService", "echo",
                java.util.List.of(type), "", "", false).parameterTypes()).containsExactly(type);
    }

    @ParameterizedTest
    @ValueSource(strings = {"void", "char", "java.lang.Character", "java.lang.Object", "java.util.Set",
            "java.time.Instant", "int[]", "[I", "com.example.Payload[]", "Payload", "com..Payload",
            "com.example.class", "com.example.Payload ", "javax.naming.InitialContext", "jdk.internal.Unsafe"})
    void rejectsUnsupportedParameterTypesWithoutEchoingTheirValues(String type) {
        assertThatIllegalArgumentException().isThrownBy(() -> new UpstreamTarget.Dubbo("demo",
                "com.example.EchoService", "echo", java.util.List.of(type), "", "", false))
                .withMessage("dubbo.parameter-types[0] is unsupported");
    }

    @ParameterizedTest
    @ValueSource(strings = {"$invoke", "$invokeAsync", "$echo", "", "two words", "class", "a.b"})
    void rejectsInvalidAndGenericEntrypointMethods(String method) {
        assertThatIllegalArgumentException().isThrownBy(() -> new UpstreamTarget.Dubbo("demo",
                "com.example.EchoService", method, java.util.List.of(), "", "", false))
                .withMessageContaining("dubbo.method");
    }

    @ParameterizedTest
    @ValueSource(strings = {"EchoService", "com..EchoService", "com.example.*", "com.example.class",
            "com.example.EchoService ", "com.example.EchoService;evil"})
    void rejectsInvalidInterfaceNames(String name) {
        assertThatIllegalArgumentException().isThrownBy(() -> new UpstreamTarget.Dubbo("demo", name,
                "echo", java.util.List.of(), "", "", false)).withMessageContaining("dubbo.interface");
    }

    @Test
    void requiresExplicitTypesAndNonNullOptionalFields() {
        assertThatIllegalArgumentException().isThrownBy(() -> new UpstreamTarget.Dubbo("demo",
                "com.example.EchoService", "echo", null, "", "", false));
        assertThatIllegalArgumentException().isThrownBy(() -> new UpstreamTarget.Dubbo("demo",
                "com.example.EchoService", "echo", java.util.List.of(), null, "", false));
        assertThatIllegalArgumentException().isThrownBy(() -> new UpstreamTarget.Dubbo("bad/service",
                "com.example.EchoService", "echo", java.util.List.of(), "", "", false));
    }

    @Test
    void parsesStaticAndServiceTargetsAndKeepsOptionalServiceBasePath() {
        assertThat(UpstreamTarget.parse(URI.create("https://example.internal/base")))
                .isInstanceOf(UpstreamTarget.Static.class);
        UpstreamTarget service = UpstreamTarget.parse(URI.create("lb://demo_provider/base"));
        assertThat(service).isInstanceOf(UpstreamTarget.Service.class);
        assertThat(((UpstreamTarget.Service) service).serviceName()).isEqualTo("demo_provider");
        assertThat(((UpstreamTarget.Service) service).rawBasePath()).isEqualTo("/base");
        assertThat(service.uri().toString()).isEqualTo("lb://demo_provider/base");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "lb://demo:8080", "lb://user:secret@demo", "lb://demo?q=1", "lb://demo#frag",
            "lb:///missing", "lb://bad name", "lb://", "ftp://example.internal",
            "http://user:secret@example.internal", "http://example.internal?q=1",
            "http://example.internal:0", "http://example.internal:65536"
    })
    void rejectsInvalidTargets(String uri) {
        assertThatIllegalArgumentException().isThrownBy(() -> UpstreamTarget.parse(URI.create(uri)));
    }

    @Test
    void serviceConstructorRequiresSafeNameAndAbsoluteBasePath() {
        assertThatIllegalArgumentException().isThrownBy(() -> new UpstreamTarget.Service("", ""));
        assertThatIllegalArgumentException().isThrownBy(() -> new UpstreamTarget.Service("demo", "relative"));
        assertThatIllegalArgumentException().isThrownBy(() -> new UpstreamTarget.Service("demo", "/a?x=1"));
    }

    @Test
    void routeRetainsUriCompatibilityAndExposesTypedTarget() {
        Route route = new Route("demo", "/api/**", java.util.Set.of("GET"),
                URI.create("lb://demo-provider/base"), 1, AuthPolicy.NONE);
        assertThat(route.upstreamUri().toString()).isEqualTo("lb://demo-provider/base");
        assertThat(route.target()).isInstanceOf(UpstreamTarget.Service.class);
        assertThat(route.target().uri()).isEqualTo(route.upstreamUri());
    }
}
