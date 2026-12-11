package com.pppp.argusgate.center.api;

/** A stored idempotent response. Bodies are safe response JSON and contain no configuration content. */
public record StoredResponse(int status, String body) {
}
