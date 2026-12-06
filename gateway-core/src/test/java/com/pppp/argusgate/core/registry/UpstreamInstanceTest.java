package com.pppp.argusgate.core.registry;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class UpstreamInstanceTest {

    @Test
    void acceptsSafeCharacterCombinationsAndFallbackIdentifiers() {
        assertThat(instance("abc.DEF_123-xyz:45").selectable()).isTrue();
        assertThat(instance("demo:DEFAULT:127.0.0.1:8082").selectable()).isTrue();
        assertThat(instance("demo:DEFAULT:fe80::1:8082").selectable()).isTrue();
        assertThat(instance("127.0.0.1#8082#DEFAULT#DEFAULT_GROUP@@demo-provider").selectable()).isTrue();
        assertThat(instance("a".repeat(256)).selectable()).isTrue();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "has space", "has\nnewline", "has\tcontrol", "has=equals", "has/slash"})
    void rejectsMissingUnsafeOrMalformedIdentifiers(String instanceId) {
        assertThat(instance(instanceId).selectable()).isFalse();
    }

    @Test
    void rejectsIdentifierLongerThan256Characters() {
        assertThat(instance("a".repeat(257)).selectable()).isFalse();
    }

    private static UpstreamInstance instance(String instanceId) {
        return new UpstreamInstance("demo", instanceId, "127.0.0.1", 8082, 1, true, true, "http");
    }
}
