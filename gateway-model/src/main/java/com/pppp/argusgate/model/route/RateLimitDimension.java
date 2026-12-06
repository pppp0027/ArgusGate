package com.pppp.argusgate.model.route;

/** The identity or scope a token bucket is shared by. */
public enum RateLimitDimension {
    ROUTE,
    API_KEY,
    OWNER,
    CLIENT_IP
}
