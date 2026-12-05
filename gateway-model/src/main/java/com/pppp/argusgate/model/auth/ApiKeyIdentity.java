package com.pppp.argusgate.model.auth;

public record ApiKeyIdentity(String keyId, String owner) {

    public ApiKeyIdentity {
        validate(keyId, "key-id");
        validate(owner, "owner");
    }

    private static void validate(String value, String field) {
        if (value == null || !value.matches("[A-Za-z0-9._-]{1,128}")) {
            throw new IllegalArgumentException(field + " must contain 1 to 128 letters, digits, dots, underscores or hyphens");
        }
    }
}
