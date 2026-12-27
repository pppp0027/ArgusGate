package com.pppp.argusgate.core.request;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class ClientIpResolverTest {
    private final ClientIpResolver resolver = new ClientIpResolver(List.of("10.0.0.0/13", "2001:db8::1"));

    @Test
    void walksMultipleFieldsFromTheNearestTrustedHop() {
        var headers = Map.of("X-Forwarded-For", List.of("192.0.2.8, 10.8.0.1", "2001:db8::1, 10.7.255.255"));
        assertThat(resolver.resolve("10.0.0.1", headers)).isEqualTo("10.8.0.1");
        assertThat(resolver.resolve("10.9.0.1", headers)).isEqualTo("10.9.0.1");
    }

    @Test
    void realIpRequiresTrustedPeerAndAnUnambiguousLiteral() {
        var real = Map.of("X-Real-IP", List.of("203.0.113.2"));
        assertThat(resolver.resolve("2001:db8::1", real)).isEqualTo("203.0.113.2");
        assertThat(resolver.resolve("192.0.2.3", real)).isEqualTo("192.0.2.3");
        assertThat(resolver.resolve("10.0.0.1", Map.of("X-Real-IP", List.of("1.1.1.1", "2.2.2.2"))))
                .isEqualTo("10.0.0.1");
        assertThat(resolver.resolve("10.0.0.1", Map.of("X-Forwarded-For", List.of("192.0.2.1, invalid"))))
                .isEqualTo("10.0.0.1");
        assertThatIllegalArgumentException().isThrownBy(() -> new ClientIpResolver(List.of("localhost")));
        assertThatIllegalArgumentException().isThrownBy(() -> new ClientIpResolver(List.of("10.0.0.1/33")));
    }
}
