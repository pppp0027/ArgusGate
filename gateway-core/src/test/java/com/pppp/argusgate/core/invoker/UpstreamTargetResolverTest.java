package com.pppp.argusgate.core.invoker;

import java.net.URI;
import java.time.Clock;
import java.util.List;
import java.util.Set;

import com.pppp.argusgate.core.config.GatewayConfigStore;
import com.pppp.argusgate.core.error.GatewayErrorCode;
import com.pppp.argusgate.core.error.GatewayException;
import com.pppp.argusgate.core.registry.ServiceDirectory;
import com.pppp.argusgate.core.registry.UpstreamInstance;
import com.pppp.argusgate.core.request.GatewayRequest;
import com.pppp.argusgate.core.request.RequestContext;
import com.pppp.argusgate.model.config.GatewayConfigCandidate;
import com.pppp.argusgate.model.route.AuthPolicy;
import com.pppp.argusgate.model.route.Route;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class UpstreamTargetResolverTest {

    @Test
    void staticTargetNeedsNoDirectoryAndKeepsLogPlaceholders() {
        Route route = route("static", "http://localhost:8082/base");
        RequestContext context = context(route);

        URI resolved = new UpstreamTargetResolver(null).resolve(route, context);

        assertThat(resolved.toString()).isEqualTo("http://localhost:8082/base");
        assertThat(context.upstreamService()).isEqualTo("-");
        assertThat(context.upstreamInstance()).isEqualTo("-");
    }

    @Test
    void serviceTargetSelectsOneInstanceAndRecordsServiceAndInstance() {
        Route route = route("demo", "lb://demo-provider/base");
        ServiceDirectory directory = new ServiceDirectory();
        directory.replace("demo-provider", List.of(
                new UpstreamInstance("demo-provider", "demo-1", "127.0.0.1", 8082, 1, true, true, "http")));
        RequestContext context = context(route);

        URI resolved = new UpstreamTargetResolver(directory).resolve(route, context);

        assertThat(resolved.toString()).isEqualTo("http://127.0.0.1:8082/base");
        assertThat(context.upstreamService()).isEqualTo("demo-provider");
        assertThat(context.upstreamInstance()).isEqualTo("demo-1");
    }

    @Test
    void serviceTargetPreservesEscapedBasePathInsteadOfEncodingItAgain() {
        Route route = route("demo", "lb://demo-provider/base%20x");
        ServiceDirectory directory = new ServiceDirectory();
        directory.replace("demo-provider", List.of(
                new UpstreamInstance("demo-provider", "demo-1", "127.0.0.1", 8082, 1, true, true, "http")));

        URI resolved = new UpstreamTargetResolver(directory).resolve(route, context(route));

        assertThat(resolved.toString()).isEqualTo("http://127.0.0.1:8082/base%20x");
        assertThat(resolved.getRawPath()).isEqualTo("/base%20x");
    }

    @Test
    void serviceTargetUsesTheSelectedInstanceSchemeIncludingHttps() {
        Route route = route("demo", "lb://demo-provider/base");
        ServiceDirectory directory = new ServiceDirectory();
        directory.replace("demo-provider", List.of(
                new UpstreamInstance("demo-provider", "demo-1", "127.0.0.1", 8443, 1, true, true, "https")));

        URI resolved = new UpstreamTargetResolver(directory).resolve(route, context(route));

        assertThat(resolved.toString()).isEqualTo("https://127.0.0.1:8443/base");
    }

    @Test
    void serviceTargetWithoutSelectableInstanceFails503ButKeepsServiceForLogging() {
        Route route = route("demo", "lb://demo-provider");
        RequestContext context = context(route);

        assertThatThrownBy(() -> new UpstreamTargetResolver(new ServiceDirectory()).resolve(route, context))
                .isInstanceOfSatisfying(GatewayException.class,
                        exception -> assertThat(exception.code()).isEqualTo(GatewayErrorCode.SERVICE_UNAVAILABLE));
        assertThat(context.upstreamService()).isEqualTo("demo-provider");
        assertThat(context.upstreamInstance()).isEqualTo("-");

        assertThatThrownBy(() -> new UpstreamTargetResolver(null).resolve(route, context))
                .isInstanceOfSatisfying(GatewayException.class,
                        exception -> assertThat(exception.code()).isEqualTo(GatewayErrorCode.SERVICE_UNAVAILABLE));
    }

    private static Route route(String id, String upstream) {
        return new Route(id, "/api/**", Set.of("GET"), URI.create(upstream), 0, AuthPolicy.NONE);
    }

    private static RequestContext context(Route route) {
        GatewayConfigStore store = new GatewayConfigStore(
                new GatewayConfigCandidate(List.of(route), List.of()), Clock.systemUTC(), true, null);
        return new RequestContext(new GatewayRequest("GET", URI.create("/api/item"), java.util.Map.of(),
                new byte[0], "127.0.0.1", "trace"), store.current());
    }
}
