package com.pppp.argusgate.core.route;

import java.net.URI;
import java.util.List;
import java.util.Set;

import com.pppp.argusgate.core.error.GatewayErrorCode;
import com.pppp.argusgate.core.error.GatewayException;
import com.pppp.argusgate.model.route.Route;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RouteTableTest {

    @Test
    void matchesExactAndSegmentBoundedPrefixes() {
        RouteTable table = new RouteTable(List.of(route("prefix", "/api/demo/**", Set.of("GET"), 2),
                route("exact", "/api/demo/health", Set.of("GET"), 0)));
        assertThat(table.match("GET", "/api/demo/health").route().routeId()).isEqualTo("exact");
        assertThat(table.match("GET", "/api/demo/echo/hello").path()).isEqualTo("/echo/hello");
        assertThat(table.match("GET", "/api/demo").path()).isEqualTo("/");
        assertThat(table.match("GET", "/api/demo/").path()).isEqualTo("/");
        assertThatThrownBy(() -> table.match("GET", "/api/demolition"))
                .isInstanceOfSatisfying(GatewayException.class,
                        ex -> assertThat(ex.code()).isEqualTo(GatewayErrorCode.ROUTE_NOT_FOUND));
    }

    @Test
    void prefersLongerPrefixAndPreservesRawEncodingAndTrailingSlash() {
        RouteTable table = new RouteTable(List.of(route("all", "/**", Set.of("GET"), 0),
                route("api", "/api/**", Set.of("GET"), 1),
                route("demo", "/api/demo/**", Set.of("GET"), 2)));
        assertThat(table.match("GET", "/api/demo/a%2Fb/").path()).isEqualTo("/a%2Fb/");
        assertThat(table.match("GET", "/api/demo/a").route().routeId()).isEqualTo("demo");
        assertThat(table.match("GET", "/").route().routeId()).isEqualTo("all");
    }

    @Test
    void methodMismatchReturnsAllowForMostSpecificPathWithoutFallingBack() {
        RouteTable table = new RouteTable(List.of(route("all", "/**", Set.of("DELETE"), 0),
                route("get", "/demo", Set.of("GET"), 0), route("post", "/demo", Set.of("POST"), 0)));
        assertThat(table.match("POST", "/demo").route().routeId()).isEqualTo("post");
        assertThatThrownBy(() -> table.match("DELETE", "/demo"))
                .isInstanceOfSatisfying(GatewayException.class, ex -> {
                    assertThat(ex.code()).isEqualTo(GatewayErrorCode.METHOD_NOT_ALLOWED);
                    assertThat(ex.headers()).containsEntry("Allow", "GET, POST");
                });
    }

    @Test
    void strippingAllLiteralPrefixSegmentsReturnsRootAtPrefixBoundary() {
        RouteTable table = new RouteTable(List.of(route("root", "/a/b/**", Set.of("GET"), 2)));
        assertThat(table.match("GET", "/a/b").path()).isEqualTo("/");
        assertThat(table.match("GET", "/a/b/").path()).isEqualTo("/");
        assertThat(table.match("GET", "/a/b/c").path()).isEqualTo("/c");
    }

    private Route route(String id, String pattern, Set<String> methods, int strip) {
        return new Route(id, pattern, methods, URI.create("http://localhost:12345"), strip,
                com.pppp.argusgate.model.route.AuthPolicy.NONE);
    }
}
