package com.pppp.argusgate.model.auth;

import java.time.Instant;
import java.util.Set;

public record ApiKey(String keyId, String owner, String keyHash, Status status,
                     Instant expiresAt, Set<String> allowedRoutes) {

    public enum Status { ACTIVE, DISABLED }

    public ApiKey {
        new ApiKeyIdentity(keyId, owner);
        if (keyHash == null || !keyHash.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("key-hash must be 64 lowercase hexadecimal characters");
        }
        if (status == null) {
            throw new IllegalArgumentException("status must be ACTIVE or DISABLED");
        }
        if (allowedRoutes == null || allowedRoutes.isEmpty()
                || allowedRoutes.stream().anyMatch(id -> id == null || id.isBlank())) {
            throw new IllegalArgumentException("allowed-routes must contain non-blank route IDs");
        }
        allowedRoutes = Set.copyOf(allowedRoutes);
    }

    public ApiKeyIdentity identity() {
        return new ApiKeyIdentity(keyId, owner);
    }

    @Override
    public String toString() {
        return "ApiKey[keyId=" + keyId + ", owner=" + owner + ", keyHash=<redacted>, status=" + status + "]";
    }
}
