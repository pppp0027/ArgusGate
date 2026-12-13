package com.pppp.argusgate.core.llm.transport;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;

/** Incremental framing; original line endings and comment heartbeats are forwarded verbatim. */
public final class SseEventDecoder {

    public static final int MAX_EVENT_BYTES = 256 * 1024;

    private final ByteArrayOutputStream pending = new ByteArrayOutputStream();
    private int lineStart;
    private boolean previousCr;
    private boolean done;
    private String payload;

    /** Consumes at most one complete nonempty event, leaving subsequent bytes in the input. */
    byte[] next(ByteBuffer input) {
        while (!done && input.hasRemaining()) {
            if (pending.size() == MAX_EVENT_BYTES) {
                throw new TransportFailure(TransportFailure.Kind.PROTOCOL);
            }
            byte value = input.get();
            pending.write(value);
            if (value == '\n') {
                int lineLength = pending.size() - lineStart - (previousCr ? 2 : 1);
                previousCr = false;
                if (lineLength != 0) {
                    lineStart = pending.size();
                    continue;
                }
                byte[] event = lineStart == 0 ? null : pending.toByteArray();
                pending.reset();
                lineStart = 0;
                if (event != null) {
                    payload = data(event);
                    done = "[DONE]".equals(payload);
                    return event;
                }
            } else {
                previousCr = value == '\r';
            }
        }
        return null;
    }

    boolean done() {
        return done;
    }

    String payload() {
        return payload;
    }

    /** SSE joins data fields with LF and removes at most one optional space after the colon. */
    public static String data(byte[] event) {
        if (event.length > MAX_EVENT_BYTES) {
            throw new TransportFailure(TransportFailure.Kind.PROTOCOL);
        }
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(event)).toString();
        } catch (CharacterCodingException invalidUtf8) {
            throw new TransportFailure(TransportFailure.Kind.PROTOCOL);
        }
        StringBuilder payload = null;
        int start = text.startsWith("﻿") ? 1 : 0;
        while (start < text.length()) {
            int lf = text.indexOf('\n', start);
            int end = lf < 0 ? text.length() : lf;
            if (end > start && text.charAt(end - 1) == '\r') {
                end--;
            }
            if (end == start) {
                break;
            }
            if (text.startsWith("data:", start) || (end - start == 4 && text.startsWith("data", start))) {
                if (payload == null) {
                    payload = new StringBuilder();
                } else {
                    payload.append('\n');
                }
                int value = Math.min(start + 5, end);
                if (value < end && text.charAt(value) == ' ') {
                    value++;
                }
                payload.append(text, value, end);
            }
            start = lf < 0 ? text.length() : lf + 1;
        }
        return payload == null ? null : payload.toString();
    }
}
