package com.pppp.argusgate.model.auth;

import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ApiKeyTest {

    @Test
    void retainsImmutablePermissionsAndRedactsHashInDiagnostics() {
        Set<String> routes = new HashSet<>(Set.of("demo"));
        ApiKey key = new ApiKey("test-key", "test-owner", "a".repeat(64), ApiKey.Status.ACTIVE, null, routes);
        routes.clear();
        assertThat(key.allowedRoutes()).containsExactly("demo");
        assertThatThrownBy(() -> key.allowedRoutes().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThat(key.identity()).isEqualTo(new ApiKeyIdentity("test-key", "test-owner"));
        assertThat(key.toString()).doesNotContain(key.keyHash());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"A000", "g000", "aaaaaaaa", "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"})
    void rejectsMalformedHashWithoutPrintingIt(String hash) {
        assertThatIllegalArgumentException().isThrownBy(
                () -> new ApiKey("test", "owner", hash, ApiKey.Status.ACTIVE, null, Set.of("demo")))
                .withMessage("key-hash must be 64 lowercase hexadecimal characters");
    }

    @Test
    void rejectsUnsafeIdentityMetadataMissingStatusAndEmptyPermissions() {
        assertThatIllegalArgumentException().isThrownBy(() -> new ApiKeyIdentity("bad\r\nid", "owner"));
        assertThatIllegalArgumentException().isThrownBy(() -> new ApiKeyIdentity("id", "owner with space"));
        assertThatIllegalArgumentException().isThrownBy(() -> new ApiKeyIdentity("id", "x".repeat(129)));
        assertThatIllegalArgumentException().isThrownBy(
                () -> new ApiKey("id", "owner", "a".repeat(64), null, null, Set.of("demo")));
        assertThatIllegalArgumentException().isThrownBy(
                () -> new ApiKey("id", "owner", "a".repeat(64), ApiKey.Status.ACTIVE, null, Set.of()));
    }
}
