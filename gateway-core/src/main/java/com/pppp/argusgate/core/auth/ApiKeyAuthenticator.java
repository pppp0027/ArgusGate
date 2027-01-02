package com.pppp.argusgate.core.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import com.pppp.argusgate.model.auth.ApiKey;
import com.pppp.argusgate.model.auth.ApiKeyIdentity;

public final class ApiKeyAuthenticator {

    public enum Failure { MISSING, INVALID, DISABLED, EXPIRED, FORBIDDEN }

    public record Result(ApiKeyIdentity identity, Failure failure, Set<String> allowedRoutes) {
        public Result {
            allowedRoutes = allowedRoutes == null ? Set.of() : Set.copyOf(allowedRoutes);
        }

        public Result(ApiKeyIdentity identity, Failure failure) {
            this(identity, failure, Set.of());
        }
    }

    private record Entry(ApiKey key, byte[] digest) { }

    private final List<Entry> entries;
    private final Clock clock;

    public ApiKeyAuthenticator(List<ApiKey> keys, Clock clock) {
        this.entries = keys.stream().map(key -> new Entry(key, HexFormat.of().parseHex(key.keyHash()))).toList();
        this.clock = clock;
    }

    public Result authenticate(List<String> values, String routeId) {
        if (values.isEmpty()) {
            return new Result(null, Failure.MISSING);
        }
        if (values.size() != 1 || !validFormat(values.get(0))) {
            return new Result(null, Failure.INVALID);
        }
        byte[] digest = sha256(values.get(0));
        ApiKey matched = null;
        for (Entry entry : entries) {
            if (MessageDigest.isEqual(digest, entry.digest())) {
                matched = entry.key();
            }
        }
        if (matched == null) {
            return new Result(null, Failure.INVALID);
        }
        if (matched.status() == ApiKey.Status.DISABLED) {
            return new Result(null, Failure.DISABLED);
        }
        Instant now = clock.instant();
        if (matched.expiresAt() != null && !now.isBefore(matched.expiresAt())) {
            return new Result(null, Failure.EXPIRED);
        }
        ApiKeyIdentity identity = matched.identity();
        return matched.allowedRoutes().contains(routeId)
                ? new Result(identity, null, matched.allowedRoutes())
                : new Result(identity, Failure.FORBIDDEN);
    }

    /** Constant-time lookup by pre-hashed API key for read-only management diagnostics. */
    public Optional<ApiKeyIdentity> findIdentityByKeyHash(String keyHash) {
        if (keyHash == null || !keyHash.matches("[0-9a-f]{64}")) {
            return Optional.empty();
        }
        byte[] digest = HexFormat.of().parseHex(keyHash);
        ApiKey matched = null;
        for (Entry entry : entries) {
            if (MessageDigest.isEqual(digest, entry.digest())) {
                matched = entry.key();
            }
        }
        return matched == null ? Optional.empty() : Optional.of(matched.identity());
    }

    private boolean validFormat(String value) {
        if (value == null || value.isEmpty() || value.length() > 256) {
            return false;
        }
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            if (character < 0x21 || character > 0x7e) {
                return false;
            }
        }
        return true;
    }

    private byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.US_ASCII));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }
}
