package com.pppp.argusgate.center.publication;

/** Remote distribution failure with a safe, retryability-only classification. */
public final class RemoteConfigException extends Exception {

    private final boolean retryable;

    public RemoteConfigException(boolean retryable) {
        super(retryable ? "remote configuration operation failed" : "remote configuration operation rejected");
        this.retryable = retryable;
    }

    public boolean retryable() {
        return retryable;
    }
}
