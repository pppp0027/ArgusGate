package com.pppp.argusgate.core.ratelimit;

import java.util.concurrent.CompletableFuture;

import com.pppp.argusgate.model.route.RateLimitPolicy;

/**
 * Rate-limit execution boundary. Implementations may use Redis or a test double, but the
 * filter only depends on this contract and never sees keys, scripts or Lettuce types.
 */
@FunctionalInterface
public interface RateLimitChecker {

    CompletableFuture<RateLimitDecision> check(String routeId, RateLimitPolicy policy, String dimensionValue);
}
