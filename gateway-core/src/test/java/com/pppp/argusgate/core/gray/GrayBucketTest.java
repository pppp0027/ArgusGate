package com.pppp.argusgate.core.gray;

import java.util.HashSet;
import java.util.Set;

import com.pppp.argusgate.model.route.GrayKey;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

class GrayBucketTest {

    @Test
    void matchesFrozenVectors() {
        assertThat(GrayBucket.bucket("demo-http", GrayKey.HEADER, "user-42")).isEqualTo(4946);
        assertThat(GrayBucket.bucket("demo-http", GrayKey.API_KEY_ID, "key-1")).isEqualTo(8080);
        assertThat(GrayBucket.bucket("demo-http", GrayKey.OWNER, "team-a")).isEqualTo(4184);
        assertThat(GrayBucket.bucket("other-route", GrayKey.HEADER, "user-42")).isEqualTo(69);
    }

    @Test
    void separatesRoutesKeysAndValues() {
        assertThat(GrayBucket.bucket("demo-http", GrayKey.HEADER, "user-42"))
                .isNotEqualTo(GrayBucket.bucket("demo-http-v2", GrayKey.HEADER, "user-42"));
        assertThat(GrayBucket.bucket("demo-http", GrayKey.HEADER, "user-42"))
                .isNotEqualTo(GrayBucket.bucket("demo-http", GrayKey.OWNER, "user-42"));
        assertThat(GrayBucket.bucket("demo-http", GrayKey.HEADER, "user-42"))
                .isNotEqualTo(GrayBucket.bucket("demo-http", GrayKey.HEADER, "user-43"));
    }

    @Test
    void expandingTheRatioOnlyAddsCandidateKeys() {
        Set<String> atFivePercent = candidatesAt(500);
        Set<String> atTenPercent = candidatesAt(1000);

        assertThat(atTenPercent).containsAll(atFivePercent);
        assertThat(atTenPercent.size()).isGreaterThan(atFivePercent.size());
        assertThat(atFivePercent.size()).isBetween(200, 300);
        assertThat(atTenPercent.size()).isBetween(450, 550);
    }

    @Test
    void rejectsMissingInputs() {
        assertThatNullPointerException().isThrownBy(() -> GrayBucket.bucket(null, GrayKey.HEADER, "x"));
        assertThatNullPointerException().isThrownBy(() -> GrayBucket.bucket("route", null, "x"));
        assertThatNullPointerException().isThrownBy(() -> GrayBucket.bucket("route", GrayKey.HEADER, null));
    }

    private static Set<String> candidatesAt(int basisPoints) {
        Set<String> result = new HashSet<>();
        for (int index = 0; index < 5000; index++) {
            String value = "user-" + index;
            if (GrayBucket.bucket("demo-http", GrayKey.HEADER, value) < basisPoints) {
                result.add(value);
            }
        }
        return result;
    }
}
