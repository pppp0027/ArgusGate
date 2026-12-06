package com.pppp.argusgate.core.resilience;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class RetryDecisionTest {

    @Test
    void retriesOnlyExplicitlySafeMethods() {
        for (String method : new String[] {"GET", "HEAD", "OPTIONS"}) {
            assertThat(RetryDecision.methodSafeToRetry(method)).as(method).isTrue();
        }
        for (String method : new String[] {"POST", "PUT", "PATCH", "DELETE", "TRACE", "CONNECT", null}) {
            assertThat(RetryDecision.methodSafeToRetry(method)).as(method).isFalse();
        }
    }

    @Test
    void retriesOnlyTransientStatusesAndUpstreamTransportFailures() {
        for (int status = 100; status <= 599; status++) {
            assertThat(RetryDecision.statusRetryable(status)).as("status %s", status)
                    .isEqualTo(status == 502 || status == 503 || status == 504);
        }
        for (AttemptFailureKind kind : AttemptFailureKind.values()) {
            assertThat(RetryDecision.failureRetryable(kind)).as(kind.name())
                    .isEqualTo(kind == AttemptFailureKind.CONNECT_FAILURE
                            || kind == AttemptFailureKind.CONNECT_TIMEOUT
                            || kind == AttemptFailureKind.RESPONSE_TIMEOUT);
        }
        assertThat(RetryDecision.failureRetryable(null)).isFalse();
    }
}
