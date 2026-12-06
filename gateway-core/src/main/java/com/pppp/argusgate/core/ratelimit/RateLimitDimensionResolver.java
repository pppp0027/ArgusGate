package com.pppp.argusgate.core.ratelimit;

import com.pppp.argusgate.core.request.RequestContext;
import com.pppp.argusgate.model.route.RateLimitPolicy;

/** Resolves the trusted bucket dimension value; raw values never enter logs or Redis keys. */
public final class RateLimitDimensionResolver {

    public String resolve(RequestContext context, RateLimitPolicy policy) {
        return switch (policy.dimension()) {
            case ROUTE -> "";
            case API_KEY -> {
                var identity = context.identity();
                if (identity == null) {
                    throw new IllegalStateException("API_KEY rate limiting requires an authenticated identity");
                }
                yield identity.keyId();
            }
            case OWNER -> {
                var identity = context.identity();
                if (identity == null) {
                    throw new IllegalStateException("OWNER rate limiting requires an authenticated identity");
                }
                yield identity.owner();
            }
            case CLIENT_IP -> normalizeRemoteAddress(context.request().remoteAddress());
        };
    }

    private String normalizeRemoteAddress(String remoteAddress) {
        return remoteAddress == null || remoteAddress.isBlank() ? "unknown" : remoteAddress;
    }
}
