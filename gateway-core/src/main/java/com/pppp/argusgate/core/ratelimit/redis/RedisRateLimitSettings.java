package com.pppp.argusgate.core.ratelimit.redis;

import java.time.Duration;
import java.util.Objects;

/** Immutable Redis connection and concurrency settings; never logged as a whole. */
public record RedisRateLimitSettings(String host, int port, String username, String password,
                                     int database, boolean ssl, Duration connectTimeout,
                                     Duration commandTimeout, int maxInFlight) {

    public RedisRateLimitSettings {
        host = Objects.requireNonNull(host, "host");
        username = username == null ? "" : username;
        password = password == null ? "" : password;
        Objects.requireNonNull(connectTimeout, "connectTimeout");
        Objects.requireNonNull(commandTimeout, "commandTimeout");
    }

    @Override
    public String toString() {
        return "RedisRateLimitSettings[host=" + host + ", port=" + port + ", database=" + database
                + ", ssl=" + ssl + ", maxInFlight=" + maxInFlight + "]";
    }
}
