package com.pppp.argusgate.core.config;

import java.time.Instant;

import com.pppp.argusgate.core.auth.ApiKeyAuthenticator;
import com.pppp.argusgate.core.route.RouteTable;

/** Compiled once, then shared by requests without mutation. */
public final class GatewayConfigSnapshot {

    private final long version;
    private final Instant loadedAt;
    private final RouteTable routes;
    private final ApiKeyAuthenticator authenticator;
    private final int routeCount;
    private final int keyCount;

    GatewayConfigSnapshot(long version, Instant loadedAt, RouteTable routes,
                          ApiKeyAuthenticator authenticator, int routeCount, int keyCount) {
        this.version = version;
        this.loadedAt = loadedAt;
        this.routes = routes;
        this.authenticator = authenticator;
        this.routeCount = routeCount;
        this.keyCount = keyCount;
    }

    public long version() { return version; }
    public Instant loadedAt() { return loadedAt; }
    public RouteTable routes() { return routes; }
    public ApiKeyAuthenticator authenticator() { return authenticator; }
    public int routeCount() { return routeCount; }
    public int keyCount() { return keyCount; }

    @Override
    public String toString() {
        return "GatewayConfigSnapshot[version=" + version + ", loadedAt=" + loadedAt
                + ", routeCount=" + routeCount + ", keyCount=" + keyCount + "]";
    }
}
