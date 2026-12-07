package com.pppp.argusgate.core.observability;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class GatewayMetricsContractTest {

    @Test
    void exposesOnlyTheFourHotPathRecordingGroups() {
        Set<String> declared = Arrays.stream(GatewayMetrics.class.getDeclaredMethods())
                .filter(method -> !method.isSynthetic())
                .map(Method::getName)
                .collect(Collectors.toSet());

        assertThat(declared).containsExactlyInAnyOrder("request", "upstreamAttempt", "retry", "rateLimit");
    }
}
