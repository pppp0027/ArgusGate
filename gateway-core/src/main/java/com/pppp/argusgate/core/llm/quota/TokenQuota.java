package com.pppp.argusgate.core.llm.quota;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;

/** A logical request holds one reservation across all deployment attempts. */
public interface TokenQuota {

    /** Only QuotaExceededException denotes a known rejection. Other failures must fail closed. */
    CompletableFuture<Reservation> reserve(String routeId, String logicalModel, String dimension, String identity,
                                           long limit, long tokens, Duration maxDuration);

    CompletableFuture<Void> settle(Reservation reservation, long actualTokens);

    CompletableFuture<Void> release(Reservation reservation);
}
