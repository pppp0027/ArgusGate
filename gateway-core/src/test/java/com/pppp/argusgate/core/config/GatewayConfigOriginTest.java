package com.pppp.argusgate.core.config;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Set;

import com.pppp.argusgate.model.config.GatewayConfigCandidate;
import com.pppp.argusgate.model.route.AuthPolicy;
import com.pppp.argusgate.model.route.GrayFallback;
import com.pppp.argusgate.model.route.GrayKey;
import com.pppp.argusgate.model.route.GrayPolicy;
import com.pppp.argusgate.model.route.RateLimitDimension;
import com.pppp.argusgate.model.route.RateLimitPolicy;
import com.pppp.argusgate.model.route.Route;
import com.pppp.argusgate.model.route.UpstreamTarget;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class GatewayConfigOriginTest {

    private static final RateLimitPolicy POLICY = new RateLimitPolicy(20, 10,
            Duration.ofSeconds(1), RateLimitDimension.OWNER);

    @Test
    void staticRevisionIsStableForTheSameCandidate() {
        GatewayConfigCandidate candidate = candidate(POLICY);
        GatewayConfigOrigin first = GatewayConfigOrigin.staticConfig(candidate);
        GatewayConfigOrigin second = GatewayConfigOrigin.staticConfig(candidate);

        assertThat(first).isEqualTo(second);
        assertThat(first.source()).isEqualTo("STATIC");
        assertThat(first.revision()).matches("[0-9a-f]{64}");
        assertThat(first.toString()).isEqualTo("STATIC:" + first.revision().substring(0, 12));
    }

    @Test
    void staticRevisionChangesForEveryRateLimitFieldAndPresence() {
        String base = GatewayConfigOrigin.staticConfig(candidate(POLICY)).revision();

        assertThat(GatewayConfigOrigin.staticConfig(candidate(null)).revision()).isNotEqualTo(base);
        assertThat(GatewayConfigOrigin.staticConfig(candidate(new RateLimitPolicy(21, 10,
                Duration.ofSeconds(1), RateLimitDimension.OWNER))).revision()).isNotEqualTo(base);
        assertThat(GatewayConfigOrigin.staticConfig(candidate(new RateLimitPolicy(20, 11,
                Duration.ofSeconds(1), RateLimitDimension.OWNER))).revision()).isNotEqualTo(base);
        assertThat(GatewayConfigOrigin.staticConfig(candidate(new RateLimitPolicy(20, 10,
                Duration.ofMillis(1001), RateLimitDimension.OWNER))).revision()).isNotEqualTo(base);
        assertThat(GatewayConfigOrigin.staticConfig(candidate(new RateLimitPolicy(20, 10,
                Duration.ofSeconds(1), RateLimitDimension.API_KEY))).revision()).isNotEqualTo(base);
    }

    @Test
    void staticRevisionIncludesPresenceAndEveryGrayField() {
        GrayPolicy basePolicy = new GrayPolicy("v1", "v2", 500, GrayKey.HEADER, "X-User-Id",
                GrayFallback.BASELINE);
        String base = grayCandidate(basePolicy).revision();

        assertThat(grayCandidate(null).revision()).isNotEqualTo(base);
        assertThat(grayCandidate(new GrayPolicy("v0", "v2", 500, GrayKey.HEADER, "X-User-Id",
                GrayFallback.BASELINE)).revision()).isNotEqualTo(base);
        assertThat(grayCandidate(new GrayPolicy("v1", "v3", 500, GrayKey.HEADER, "X-User-Id",
                GrayFallback.BASELINE)).revision()).isNotEqualTo(base);
        assertThat(grayCandidate(new GrayPolicy("v1", "v2", 501, GrayKey.HEADER, "X-User-Id",
                GrayFallback.BASELINE)).revision()).isNotEqualTo(base);
        assertThat(grayCandidate(new GrayPolicy("v1", "v2", 500, GrayKey.OWNER, null,
                GrayFallback.BASELINE)).revision()).isNotEqualTo(base);
        assertThat(grayCandidate(new GrayPolicy("v1", "v2", 500, GrayKey.HEADER, "X-Other-Id",
                GrayFallback.BASELINE)).revision()).isNotEqualTo(base);
        assertThat(grayCandidate(new GrayPolicy("v1", "v2", 500, GrayKey.HEADER, "X-User-Id",
                GrayFallback.FAIL)).revision()).isNotEqualTo(base);
    }

    private static GatewayConfigOrigin grayCandidate(GrayPolicy gray) {
        AuthPolicy auth = gray != null
                && (gray.key() == GrayKey.API_KEY_ID || gray.key() == GrayKey.OWNER)
                ? AuthPolicy.API_KEY : AuthPolicy.NONE;
        Route route = new Route("demo", "/api/**", Set.of("GET"),
                new UpstreamTarget.Service("demo-provider", ""), 0, auth, null, null, gray);
        return GatewayConfigOrigin.staticConfig(new GatewayConfigCandidate(List.of(route), List.of()));
    }

    @Test
    void nacosRevisionDependsOnWholeContentOnly() {
        assertThat(GatewayConfigOrigin.nacos("first").revision())
                .isEqualTo(GatewayConfigOrigin.digest("first"))
                .isNotEqualTo(GatewayConfigOrigin.nacos("second").revision());
    }

    private static GatewayConfigCandidate candidate(RateLimitPolicy policy) {
        Route route = new Route("demo", "/api/**", Set.of("GET"), URI.create("http://localhost:12345"),
                0, policy == null ? AuthPolicy.NONE : AuthPolicy.API_KEY, policy);
        return new GatewayConfigCandidate(List.of(route), List.of());
    }
}
