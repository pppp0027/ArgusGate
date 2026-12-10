package com.pppp.argusgate.core.invoker;

import com.pppp.argusgate.core.error.GatewayErrorCode;
import com.pppp.argusgate.core.error.GatewayException;
import com.pppp.argusgate.core.resilience.AttemptFailureKind;

/** Safe protocol failure: downstream accounting and retry eligibility are independent. */
public final class UpstreamCallException extends GatewayException {
    private final boolean downstreamFailure;
    private final boolean retryable;
    private final AttemptFailureKind kind;

    public UpstreamCallException(GatewayErrorCode code, boolean downstreamFailure, boolean retryable,
                                 AttemptFailureKind kind) {
        super(code);
        this.downstreamFailure = downstreamFailure;
        this.retryable = retryable;
        this.kind = kind;
    }
    public boolean downstreamFailure() { return downstreamFailure; }
    public boolean retryable() { return retryable; }
    public AttemptFailureKind kind() { return kind; }
}
