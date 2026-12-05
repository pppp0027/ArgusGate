package com.pppp.argusgate.model.route;

import java.net.URI;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class RouteTest {

    @Test
    void normalizesMethodsAndMakesThemImmutable() {
        Route route = route("/api/**", Set.of("get", "POST"), URI.create("https://localhost/base"), 1);
        assertThat(route.methods()).containsExactlyInAnyOrder("GET", "POST");
        org.junit.jupiter.api.Assertions.assertThrows(UnsupportedOperationException.class,
                () -> route.methods().add("DELETE"));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"api/demo", "//host/path", "/api/*", "/api/**/test", "/api?x=1", "/api#x", "/a b", "/a%GG"})
    void rejectsInvalidPatterns(String pattern) {
        assertThatIllegalArgumentException().isThrownBy(
                () -> route(pattern, Set.of("GET"), URI.create("http://localhost:8082"), 0));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ftp://localhost", "http:/missing-host", "http://user:secret@localhost", "http://localhost?q=1", "http://localhost/#x", "http://localhost:0", "http://localhost:65536"})
    void rejectsInvalidUpstreams(String uri) {
        assertThatIllegalArgumentException().isThrownBy(
                () -> route("/**", Set.of("GET"), URI.create(uri), 0));
    }

    @Test
    void rejectsMissingIdMethodsAndNegativeStripPrefix() {
        assertThatIllegalArgumentException().isThrownBy(
                () -> new Route(" ", "/", Set.of("GET"), URI.create("http://localhost"), 0, AuthPolicy.NONE));
        assertThatIllegalArgumentException().isThrownBy(
                () -> route("/", Set.of(), URI.create("http://localhost"), 0));
        assertThatIllegalArgumentException().isThrownBy(
                () -> route("/", Set.of("BAD METHOD"), URI.create("http://localhost"), 0));
        assertThatIllegalArgumentException().isThrownBy(
                () -> route("/", Set.of("GET"), URI.create("http://localhost"), -1));
    }

    @ParameterizedTest
    @CsvSource({"/api/demo/**, 2", "/api/demo, 2", "/api/demo/, 2", "/**, 0", "/, 0"})
    void stripPrefixCannotExceedLiteralPatternSegments(String pattern, int maximum) {
        assertThat(route(pattern, Set.of("GET"), URI.create("http://localhost"), maximum).stripPrefix())
                .isEqualTo(maximum);
        assertThatIllegalArgumentException().isThrownBy(
                () -> route(pattern, Set.of("GET"), URI.create("http://localhost"), maximum + 1))
                .withMessageContaining("strip-prefix");
    }

    @Test
    void requiresExplicitAuthPolicy() {
        assertThatIllegalArgumentException().isThrownBy(
                () -> new Route("demo", "/", Set.of("GET"), URI.create("http://localhost"), 0, null))
                .withMessageContaining("auth-policy");
    }

    private Route route(String pattern, Set<String> methods, URI upstream, int stripPrefix) {
        return new Route("demo", pattern, methods, upstream, stripPrefix, AuthPolicy.NONE);
    }
}
