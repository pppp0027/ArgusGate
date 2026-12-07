package com.pppp.argusgate.core.observability;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class MetricLabelsTest {

    @Test
    void routeFallsBackToUnmatchedAndSanitizesToAFixedLength() {
        assertThat(MetricLabels.route(null)).isEqualTo("unmatched");
        assertThat(MetricLabels.route(" ")).isEqualTo("unmatched");
        assertThat(MetricLabels.route("bad route/with spaces")).isEqualTo("bad_route_with_spaces");
        assertThat(MetricLabels.route("x".repeat(200))).hasSize(128);
    }

    @Test
    void blankServiceNamesDoNotReuseTheUnmatchedRouteSemantic() {
        assertThat(MetricLabels.service(null)).isEqualTo("unknown");
        assertThat(MetricLabels.service(" ")).isEqualTo("unknown");
        assertThat(MetricLabels.service("demo-provider")).isEqualTo("demo-provider");
        assertThat(MetricLabels.service("bad service/name")).isEqualTo("bad_service_name");
    }

    @Test
    void methodKeepsKnownMethodsAndNormalizesUnknownValues() {
        assertThat(MetricLabels.method("get")).isEqualTo("GET");
        assertThat(MetricLabels.method("DELETE")).isEqualTo("DELETE");
        assertThat(MetricLabels.method("BREW")).isEqualTo("OTHER");
        assertThat(MetricLabels.method(null)).isEqualTo("OTHER");
    }
}
