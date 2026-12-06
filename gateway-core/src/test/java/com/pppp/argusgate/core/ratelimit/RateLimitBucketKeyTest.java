package com.pppp.argusgate.core.ratelimit;

import com.pppp.argusgate.model.route.RateLimitDimension;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class RateLimitBucketKeyTest {

    @Test
    void producesPrefixedLowercaseSha256Digest() {
        String key = RateLimitBucketKey.from("demo", RateLimitDimension.OWNER, "test-owner");

        assertThat(key).startsWith(RateLimitBucketKey.PREFIX);
        assertThat(key.substring(RateLimitBucketKey.PREFIX.length())).matches("[0-9a-f]{64}");
        assertThat(key).doesNotContain("demo", "test-owner", RateLimitDimension.OWNER.name());
    }

    @Test
    void isDeterministicAndSeparatesRouteDimensionAndValue() {
        String base = RateLimitBucketKey.from("demo", RateLimitDimension.OWNER, "test-owner");

        assertThat(RateLimitBucketKey.from("demo", RateLimitDimension.OWNER, "test-owner")).isEqualTo(base);
        assertThat(RateLimitBucketKey.from("other", RateLimitDimension.OWNER, "test-owner")).isNotEqualTo(base);
        assertThat(RateLimitBucketKey.from("demo", RateLimitDimension.API_KEY, "test-owner")).isNotEqualTo(base);
        assertThat(RateLimitBucketKey.from("demo", RateLimitDimension.OWNER, "other-owner")).isNotEqualTo(base);
    }

    @Test
    void lengthPrefixesFieldsSoBoundariesCannotCollide() {
        assertThat(RateLimitBucketKey.from("ab", RateLimitDimension.ROUTE, "c"))
                .isNotEqualTo(RateLimitBucketKey.from("a", RateLimitDimension.ROUTE, "bc"));
        assertThat(RateLimitBucketKey.from("demo", RateLimitDimension.ROUTE, ""))
                .isNotEqualTo(RateLimitBucketKey.from("demo", RateLimitDimension.ROUTE, "unknown"));
    }

    @Test
    void treatsNullDimensionValueAsEmptyWithoutThrowing() {
        assertThat(RateLimitBucketKey.from("demo", RateLimitDimension.CLIENT_IP, null))
                .isEqualTo(RateLimitBucketKey.from("demo", RateLimitDimension.CLIENT_IP, ""));
    }
}
