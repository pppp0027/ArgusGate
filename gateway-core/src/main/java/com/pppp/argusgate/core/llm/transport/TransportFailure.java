package com.pppp.argusgate.core.llm.transport;

/** A safe failure category. Never attach upstream messages, headers, body or URI. */
public final class TransportFailure extends RuntimeException {

    public enum Kind {
        /** Connection establishment failed; no provider request was sent. */
        CONNECT,
        FIRST_BYTE_TIMEOUT,
        /** Possibly sent; no full SSE event or non-stream body byte received. */
        BEFORE_BODY,
        PROTOCOL,
        ABORTED,
        IDLE_TIMEOUT
    }

    private final Kind kind;

    public TransportFailure(Kind kind) {
        super(kind.name());
        this.kind = kind;
    }

    public Kind kind() {
        return kind;
    }
}
