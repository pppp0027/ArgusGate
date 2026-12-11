package com.pppp.argusgate.center.api;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class IdempotencyServiceTest {

    private static final UUID TARGET = UUID.fromString("00000000-0000-0000-0000-000000000001");

    @Test
    void sameIdentityHasStableSha256() {
        String hash = hash(IdempotencyService.PUBLISH, TARGET, "{}");

        assertThat(hash).matches("[0-9a-f]{64}")
                .isEqualTo(hash(IdempotencyService.PUBLISH, TARGET, "{}"));
    }

    @Test
    void operationAndOptionalTargetArePartOfIdentity() {
        String hash = hash(IdempotencyService.PUBLISH, TARGET, "{}");

        assertThat(hash)
                .isNotEqualTo(hash(IdempotencyService.ROLLBACK, TARGET, "{}"))
                .isNotEqualTo(hash(IdempotencyService.PUBLISH, UUID.randomUUID(), "{}"))
                .isNotEqualTo(hash(IdempotencyService.PUBLISH, null, "{}"));
        assertThat(hash(IdempotencyService.CREATE_DRAFT, null, "{}"))
                .isNotEqualTo(hash(IdempotencyService.IMPORT, null, "{}"));
    }

    @Test
    void preservesExactBodyBytesInsteadOfNormalizingJson() {
        assertThat(hash(IdempotencyService.CREATE_DRAFT, null, "{}"))
                .isNotEqualTo(hash(IdempotencyService.CREATE_DRAFT, null, "{ }"));
    }

    @Test
    void lengthPrefixesSeparateOtherwiseIdenticalConcatenations() {
        // Both naive operation + body encodings would be "ABC".
        assertThat(hash("A", null, "BC")).isNotEqualTo(hash("AB", null, "C"));
        assertThat(hash("", null, "A")).isNotEqualTo(hash("A", null, ""));
    }

    private static String hash(String operation, UUID target, String body) {
        return IdempotencyService.requestHash(operation, target, body.getBytes(StandardCharsets.UTF_8));
    }
}
