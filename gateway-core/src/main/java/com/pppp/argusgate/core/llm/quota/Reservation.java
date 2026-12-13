package com.pppp.argusgate.core.llm.quota;

/** Carries the original UTC window's opaque key, even if settlement happens on the next day. */
public record Reservation(String key, String id, long tokens, long expiresAtMillis) {

    @Override
    public String toString() {
        return "Reservation[tokens=" + tokens + ", expiresAtMillis=" + expiresAtMillis + "]";
    }
}
