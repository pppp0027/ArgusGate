package com.pppp.argusgate.model.config;

import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import com.pppp.argusgate.model.auth.ApiKey;
import com.pppp.argusgate.model.route.AuthPolicy;
import com.pppp.argusgate.model.route.Route;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GatewayConfigCandidateTest {

    // SHA-256 of the explicit test value "test-only-api-key".
    private static final String HASH = "84a3441a2ab0ae44267ee4a2d80df899b645f71fec8b5d50547946fa820946cc";

    @Test
    void copiesListsAndNestedCollectionsAndExposesOnlyImmutableCollections() {
        Set<String> methods = new LinkedHashSet<>(Set.of("GET"));
        Set<String> allowed = new LinkedHashSet<>(Set.of("demo"));
        List<Route> routes = new ArrayList<>(List.of(new Route("demo", "/**", methods,
                URI.create("http://localhost:12345"), 0, AuthPolicy.API_KEY)));
        List<ApiKey> keys = new ArrayList<>(List.of(new ApiKey("test", "owner", HASH,
                ApiKey.Status.ACTIVE, null, allowed)));
        GatewayConfigCandidate candidate = new GatewayConfigCandidate(routes, keys);
        routes.clear();
        keys.clear();
        methods.clear();
        allowed.clear();
        assertThat(candidate.routes()).hasSize(1);
        assertThat(candidate.apiKeys()).hasSize(1);
        assertThat(candidate.routes().get(0).methods()).containsExactly("GET");
        assertThat(candidate.apiKeys().get(0).allowedRoutes()).containsExactly("demo");
        assertThatThrownBy(() -> candidate.routes().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> candidate.apiKeys().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> candidate.routes().get(0).methods().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> candidate.apiKeys().get(0).allowedRoutes().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThat(candidate.toString()).isEqualTo("GatewayConfigCandidate[routeCount=1, keyCount=1]")
                .doesNotContain(HASH, "http://", "owner");
    }

    @Test
    void reportsNullListsAndEntriesWithoutDumpingConfiguration() {
        assertThatIllegalArgumentException().isThrownBy(() -> new GatewayConfigCandidate(null, List.of()))
                .withMessage("argusgate.routes must not be null");
        assertThatIllegalArgumentException().isThrownBy(() -> new GatewayConfigCandidate(List.of(), null))
                .withMessage("argusgate.api-keys must not be null");
        assertThatIllegalArgumentException().isThrownBy(() -> new GatewayConfigCandidate(Arrays.asList((Route) null), List.of()))
                .withMessage("argusgate.routes[0] must not be null");
        assertThatIllegalArgumentException().isThrownBy(() -> new GatewayConfigCandidate(List.of(), Arrays.asList((ApiKey) null)))
                .withMessage("argusgate.api-keys[0] must not be null");
    }
}
