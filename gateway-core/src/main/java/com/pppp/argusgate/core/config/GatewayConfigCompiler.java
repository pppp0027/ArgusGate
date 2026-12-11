package com.pppp.argusgate.core.config;

import java.time.Clock;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;

import com.pppp.argusgate.core.auth.ApiKeyAuthenticator;
import com.pppp.argusgate.core.route.RouteTable;
import com.pppp.argusgate.model.config.GatewayConfigCandidate;
import com.pppp.argusgate.model.config.GatewayConfigCapabilities;
import com.pppp.argusgate.model.config.GatewayConfigValidator;
import com.pppp.argusgate.model.route.Route;
import com.pppp.argusgate.model.route.UpstreamTarget;

/**
 * Runtime compilation: shared whole-configuration validation first, then the gateway-only
 * route table, authenticator and snapshot. The compile lock and publication live in
 * {@link GatewayConfigStore}.
 */
public final class GatewayConfigCompiler {

    private final Clock clock;
    private final GatewayConfigCapabilities capabilities;

    public GatewayConfigCompiler(Clock clock) {
        this(clock, new GatewayConfigCapabilities(false, false));
    }

    public GatewayConfigCompiler(Clock clock, boolean discoveryEnabled) {
        this(clock, new GatewayConfigCapabilities(discoveryEnabled, false));
    }

    public GatewayConfigCompiler(Clock clock, GatewayConfigCapabilities capabilities) {
        this.clock = Objects.requireNonNull(clock);
        this.capabilities = Objects.requireNonNull(capabilities);
    }

    public GatewayConfigSnapshot compile(GatewayConfigCandidate candidate, long version) {
        return compile(candidate, version, null);
    }

    public GatewayConfigSnapshot compile(GatewayConfigCandidate candidate, long version, GatewayConfigOrigin origin) {
        if (candidate == null) {
            throw new IllegalArgumentException("argusgate configuration candidate must not be null");
        }
        if (version < 1) {
            throw new IllegalArgumentException("config.version must be positive");
        }
        GatewayConfigValidator.validate(candidate, capabilities);
        Set<String> services = new HashSet<>();
        for (Route route : candidate.routes()) {
            if (route.target() instanceof UpstreamTarget.Service service) {
                services.add(service.serviceName());
            } else if (route.target() instanceof UpstreamTarget.Dubbo dubbo) {
                services.add(dubbo.serviceName());
            }
        }
        RouteTable routes = new RouteTable(candidate.routes());
        ApiKeyAuthenticator authenticator = new ApiKeyAuthenticator(candidate.apiKeys(), clock);
        return new GatewayConfigSnapshot(version, clock.instant(), routes, authenticator,
                candidate.routes().size(), candidate.apiKeys().size(),
                origin == null ? GatewayConfigOrigin.staticConfig(candidate) : origin, services);
    }
}
