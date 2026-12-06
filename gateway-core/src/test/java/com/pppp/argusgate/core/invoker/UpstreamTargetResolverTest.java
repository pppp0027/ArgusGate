package com.pppp.argusgate.core.invoker;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Set;

import com.pppp.argusgate.core.config.GatewayConfigStore;
import com.pppp.argusgate.core.registry.ServiceDirectory;
import com.pppp.argusgate.core.registry.UpstreamInstance;
import com.pppp.argusgate.core.request.GatewayRequest;
import com.pppp.argusgate.core.request.RequestContext;
import com.pppp.argusgate.model.config.GatewayConfigCandidate;
import com.pppp.argusgate.model.route.AuthPolicy;
import com.pppp.argusgate.model.route.Route;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class UpstreamTargetResolverTest {

    @Test
    void staticTargetNeedsNoDirectoryAndKeepsLogPlaceholders() {
        Route route = route("static", "http://localhost:8082/base");
        RequestContext context = context(route);

        ResolvedTarget resolved = new UpstreamTargetResolver(null)
                .resolveForAttempt(route, context, Set.of(), Instant.EPOCH).orElseThrow();

        assertThat(resolved.base().toString()).isEqualTo("http://localhost:8082/base");
        assertThat(resolved.instance()).isNull();
        assertThat(resolved.selection()).isNull();
        assertThat(context.upstreamService()).isEqualTo("-");
        assertThat(context.upstreamInstance()).isEqualTo("-");
    }

    @Test
    void serviceTargetSelectsOneInstanceButDefersInstanceLoggingUntilDispatch() {
        Route route = route("demo", "lb://demo-provider/base");
        ServiceDirectory directory = new ServiceDirectory();
        directory.replace("demo-provider", List.of(
                new UpstreamInstance("demo-provider", "demo-1", "127.0.0.1", 8082, 1, true, true, "http")));
        RequestContext context = context(route);

        ResolvedTarget resolved = new UpstreamTargetResolver(directory)
                .resolveForAttempt(route, context, Set.of(), Instant.EPOCH).orElseThrow();

        assertThat(resolved.base().toString()).isEqualTo("http://127.0.0.1:8082/base");
        assertThat(resolved.instance().instanceId()).isEqualTo("demo-1");
        assertThat(resolved.selection().instance()).isEqualTo(resolved.instance());
        assertThat(context.upstreamService()).isEqualTo("demo-provider");
        assertThat(context.upstreamInstance()).isEqualTo("-");
        assertThat(context.upstreamAttempts()).isZero();
    }

    @Test
    void serviceTargetPreservesEscapedBasePathInsteadOfEncodingItAgain() {
        Route route = route("demo", "lb://demo-provider/base%20x");
        ServiceDirectory directory = new ServiceDirectory();
        directory.replace("demo-provider", List.of(
                new UpstreamInstance("demo-provider", "demo-1", "127.0.0.1", 8082, 1, true, true, "http")));

        URI resolved = new UpstreamTargetResolver(directory)
                .resolveForAttempt(route, context(route), Set.of(), Instant.EPOCH).orElseThrow().base();

        assertThat(resolved.toString()).isEqualTo("http://127.0.0.1:8082/base%20x");
        assertThat(resolved.getRawPath()).isEqualTo("/base%20x");
    }

    @Test
    void serviceTargetUsesTheSelectedInstanceSchemeIncludingHttps() {
        Route route = route("demo", "lb://demo-provider/base");
        ServiceDirectory directory = new ServiceDirectory();
        directory.replace("demo-provider", List.of(
                new UpstreamInstance("demo-provider", "demo-1", "127.0.0.1", 8443, 1, true, true, "https")));

        URI resolved = new UpstreamTargetResolver(directory)
                .resolveForAttempt(route, context(route), Set.of(), Instant.EPOCH).orElseThrow().base();

        assertThat(resolved.toString()).isEqualTo("https://127.0.0.1:8443/base");
    }

    @Test
    void serviceTargetWithoutSelectableInstanceReturnsEmptyForOrchestratorButKeepsServiceForLogging() {
        Route route = route("demo", "lb://demo-provider");
        RequestContext context = context(route);

        assertThat(new UpstreamTargetResolver(new ServiceDirectory())
                .resolveForAttempt(route, context, Set.of(), Instant.EPOCH)).isEmpty();
        assertThat(context.upstreamService()).isEqualTo("demo-provider");
        assertThat(context.upstreamInstance()).isEqualTo("-");
        assertThat(context.upstreamAttempts()).isZero();

        assertThat(new UpstreamTargetResolver(null)
                .resolveForAttempt(route, context, Set.of(), Instant.EPOCH)).isEmpty();
    }

    @Test
    void serviceTargetExcludesAlreadyAttemptedInstancesWithoutChangingLastDispatchedInstance() {
        Route route = route("demo", "lb://demo-provider");
        ServiceDirectory directory = new ServiceDirectory();
        directory.replace("demo-provider", List.of(
                new UpstreamInstance("demo-provider", "demo-1", "127.0.0.1", 8082, 1, true, true, "http"),
                new UpstreamInstance("demo-provider", "demo-2", "127.0.0.1", 8083, 1, true, true, "http")));
        RequestContext context = context(route);
        context.upstreamInstance("demo-1");
        UpstreamTargetResolver resolver = new UpstreamTargetResolver(directory);

        ResolvedTarget resolved = resolver.resolveForAttempt(route, context, Set.of("demo-1"), Instant.EPOCH)
                .orElseThrow();

        assertThat(resolved.instance().instanceId()).isEqualTo("demo-2");
        assertThat(context.upstreamInstance()).isEqualTo("demo-1");
        assertThat(resolver.resolveForAttempt(route, context, Set.of("demo-1", "demo-2"), Instant.EPOCH))
                .isEmpty();
        assertThat(context.upstreamInstance()).isEqualTo("demo-1");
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
