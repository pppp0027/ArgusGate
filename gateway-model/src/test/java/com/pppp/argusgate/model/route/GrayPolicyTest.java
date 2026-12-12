package com.pppp.argusgate.model.route;

import java.util.Set;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class GrayPolicyTest {

    @Test
    void defaultsToBaselineFallbackAndKeepsExplicitValues() {
        GrayPolicy defaults = new GrayPolicy("v1", "v2", 500, GrayKey.HEADER, "X-User-Id");
        assertThat(defaults.fallback()).isEqualTo(GrayFallback.BASELINE);
        assertThat(defaults.headerName()).isEqualTo("X-User-Id");

        GrayPolicy explicit = new GrayPolicy("v1", "v2", 10_000, GrayKey.API_KEY_ID, null,
                GrayFallback.FAIL);
        assertThat(explicit.fallback()).isEqualTo(GrayFallback.FAIL);
        assertThat(explicit.candidateBasisPoints()).isEqualTo(10_000);
    }

    @Test
    void acceptsZeroBasisPointsAndCaseSensitiveVersionNames() {
        GrayPolicy policy = new GrayPolicy("V1", "v1", 0, GrayKey.OWNER, null, GrayFallback.FAIL);
        assertThat(policy.baselineVersion()).isEqualTo("V1");
        assertThat(policy.candidateVersion()).isEqualTo("v1");
    }

    @Test
    void acceptsSingleBasisPointStepsAtBothEndsOfTheRange() {
        for (int points : new int[] {0, 1, 9999, 10000}) {
            assertThat(new GrayPolicy("v1", "v2", points, GrayKey.OWNER).candidateBasisPoints()).isEqualTo(points);
        }
    }

    @Test
    void rejectsInvalidVersionsAndBasisPoints() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new GrayPolicy("v1", "v1", 100, GrayKey.OWNER))
                .withMessageContaining("differ");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new GrayPolicy(null, "v2", 100, GrayKey.OWNER))
                .withMessageContaining("baseline-version");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new GrayPolicy("v1", "", 100, GrayKey.OWNER))
                .withMessageContaining("candidate-version");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new GrayPolicy("v1", "v 2", 100, GrayKey.OWNER))
                .withMessageContaining("candidate-version");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new GrayPolicy("v1", "v\n2", 100, GrayKey.OWNER))
                .withMessageContaining("candidate-version");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new GrayPolicy("v1", "v".repeat(129), 100, GrayKey.OWNER))
                .withMessageContaining("candidate-version");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new GrayPolicy("v1", "v2", -1, GrayKey.OWNER))
                .withMessageContaining("candidate-basis-points");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new GrayPolicy("v1", "v2", 10_001, GrayKey.OWNER))
                .withMessageContaining("candidate-basis-points");
    }

    @Test
    void rejectsThePublicTraceHeaderRegardlessOfCase() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new GrayPolicy("v1", "v2", 100, GrayKey.HEADER, "x-TrAcE-iD"))
                .withMessageContaining("gray.header-name");
    }

    @Test
    void headerNameIsRequiredOnlyForHeaderKeys() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new GrayPolicy("v1", "v2", 100, GrayKey.HEADER, null))
                .withMessageContaining("header-name");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new GrayPolicy("v1", "v2", 100, GrayKey.OWNER, "X-User-Id"))
                .withMessageContaining("only allowed");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new GrayPolicy("v1", "v2", 100, GrayKey.HEADER, "X User"))
                .withMessageContaining("valid HTTP token");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new GrayPolicy("v1", "v2", 100, GrayKey.HEADER, "X".repeat(65)))
                .withMessageContaining("valid HTTP token");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new GrayPolicy("v1", "v2", 100, null))
                .withMessageContaining("gray.key");
    }

    @Test
    void routeRejectsIdentityKeysWithoutApiKeyAuthenticationButAllowsHeaderKeys() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> route(AuthPolicy.NONE, new GrayPolicy("v1", "v2", 100, GrayKey.API_KEY_ID)))
                .withMessageContaining("auth-policy API_KEY");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> route(AuthPolicy.NONE, new GrayPolicy("v1", "v2", 100, GrayKey.OWNER)))
                .withMessageContaining("auth-policy API_KEY");

        Route header = route(AuthPolicy.NONE,
                new GrayPolicy("v1", "v2", 100, GrayKey.HEADER, "X-User-Id"));
        assertThat(header.grayPolicy().key()).isEqualTo(GrayKey.HEADER);

        Route identity = route(AuthPolicy.API_KEY,
                new GrayPolicy("v1", "v2", 100, GrayKey.OWNER));
        assertThat(identity.grayPolicy().key()).isEqualTo(GrayKey.OWNER);
    }

    private static Route route(AuthPolicy auth, GrayPolicy gray) {
        return new Route("demo", "/api/**", Set.of("GET"), new UpstreamTarget.Service("demo-provider", ""),
                0, auth, null, null, gray);
    }
}
