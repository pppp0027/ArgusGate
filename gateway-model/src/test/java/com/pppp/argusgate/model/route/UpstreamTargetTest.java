package com.pppp.argusgate.model.route;

import java.net.URI;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class UpstreamTargetTest {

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
