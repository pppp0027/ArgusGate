package com.pppp.argusgate.core.stream;

/** First cancellation cause recorded for one logical request or stream. */
public enum CancellationSource {
    UNSPECIFIED("cancelled"),
    CLIENT_DISCONNECTED("client_disconnected"),
    SHUTDOWN("shutdown_cancelled");

    private final String outcome;

    CancellationSource(String outcome) {
        this.outcome = outcome;
    }

    public String outcome() {
        return outcome;
    }
}
