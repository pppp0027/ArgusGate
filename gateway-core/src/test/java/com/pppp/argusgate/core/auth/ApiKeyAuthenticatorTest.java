package com.pppp.argusgate.core.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

import com.pppp.argusgate.model.auth.ApiKey;
import com.pppp.argusgate.model.auth.ApiKeyIdentity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class ApiKeyAuthenticatorTest {

    private static final Instant NOW = Instant.parse("2026-12-05T00:00:00Z");
    private static final String TEST_KEY = "test-only-api-key";
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    @Test
    void validKeyAuthenticatesAndHasRoutePermission() throws Exception {
        ApiKeyAuthenticator authenticator = authenticator(ApiKey.Status.ACTIVE, NOW.plusSeconds(1));
        assertThat(authenticator.authenticate(List.of(TEST_KEY), "demo"))
                .isEqualTo(new ApiKeyAuthenticator.Result(new ApiKeyIdentity("test", "owner"), null, Set.of("demo")));
    }

    @Test
    void missingAndUnknownKeysDoNotAuthenticate() throws Exception {
        ApiKeyAuthenticator authenticator = authenticator(ApiKey.Status.ACTIVE, null);
        assertThat(authenticator.authenticate(List.of(), "demo").failure()).isEqualTo(ApiKeyAuthenticator.Failure.MISSING);
        assertThat(authenticator.authenticate(List.of("test-only-wrong-key"), "demo").failure())
                .isEqualTo(ApiKeyAuthenticator.Failure.INVALID);
        assertThat(authenticator.authenticate(List.of(TEST_KEY, TEST_KEY), "demo").failure())
                .isEqualTo(ApiKeyAuthenticator.Failure.INVALID);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", " key", "key ", "test\tkey", "test\nkey", "测试key", "test\u007fkey"})
    void malformedValuesAreRejected(String value) throws Exception {
        assertThat(authenticator(ApiKey.Status.ACTIVE, null).authenticate(List.of(value), "demo").failure())
                .isEqualTo(ApiKeyAuthenticator.Failure.INVALID);
    }

    @Test
    void enforcesMaximumKeyLength() throws Exception {
        String longest = "x".repeat(256);
        ApiKeyAuthenticator authenticator = new ApiKeyAuthenticator(List.of(key("longest", longest,
                ApiKey.Status.ACTIVE, null)), CLOCK);
        assertThat(authenticator.authenticate(List.of(longest), "demo").failure()).isNull();
        assertThat(authenticator.authenticate(List.of(longest + "x"), "demo").failure())
                .isEqualTo(ApiKeyAuthenticator.Failure.INVALID);
    }

    @Test
    void disabledAndExpiredKeysDoNotExposeAnIdentity() throws Exception {
        assertThat(authenticator(ApiKey.Status.DISABLED, null).authenticate(List.of(TEST_KEY), "demo"))
                .isEqualTo(new ApiKeyAuthenticator.Result(null, ApiKeyAuthenticator.Failure.DISABLED));
        assertThat(authenticator(ApiKey.Status.ACTIVE, NOW.minusSeconds(1)).authenticate(List.of(TEST_KEY), "demo"))
                .isEqualTo(new ApiKeyAuthenticator.Result(null, ApiKeyAuthenticator.Failure.EXPIRED));
        assertThat(authenticator(ApiKey.Status.ACTIVE, NOW).authenticate(List.of(TEST_KEY), "demo"))
                .isEqualTo(new ApiKeyAuthenticator.Result(null, ApiKeyAuthenticator.Failure.EXPIRED));
    }

    @Test
    void permissionsAreCheckedAfterAuthentication() throws Exception {
        assertThat(authenticator(ApiKey.Status.ACTIVE, null).authenticate(List.of(TEST_KEY), "other"))
                .isEqualTo(new ApiKeyAuthenticator.Result(new ApiKeyIdentity("test", "owner"),
                        ApiKeyAuthenticator.Failure.FORBIDDEN));
    }

    @Test
    void multipleKeysForSameOwnerCanCoexist() throws Exception {
        ApiKeyAuthenticator authenticator = new ApiKeyAuthenticator(List.of(
                key("old", "test-only-old-key", ApiKey.Status.ACTIVE, null),
                key("new", "test-only-new-key", ApiKey.Status.ACTIVE, null)), CLOCK);
        assertThat(authenticator.authenticate(List.of("test-only-old-key"), "demo").identity().keyId()).isEqualTo("old");
        assertThat(authenticator.authenticate(List.of("test-only-new-key"), "demo").identity().keyId()).isEqualTo("new");
    }

    private ApiKeyAuthenticator authenticator(ApiKey.Status status, Instant expiresAt) throws Exception {
        return new ApiKeyAuthenticator(List.of(key("test", TEST_KEY, status, expiresAt)), CLOCK);
    }

    private ApiKey key(String id, String plaintext, ApiKey.Status status, Instant expiresAt) throws Exception {
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(plaintext.getBytes(StandardCharsets.US_ASCII)));
        return new ApiKey(id, "owner", hash, status, expiresAt, Set.of("demo"));
    }
}
