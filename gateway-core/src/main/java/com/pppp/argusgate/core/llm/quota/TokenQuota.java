package com.pppp.argusgate.core.llm.quota;

import java.math.BigInteger;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;

/** A logical request holds one reservation across all deployment attempts. */
public interface TokenQuota {

    /** Immutable read-only snapshot of one UTC daily quota window. */
    record QuotaSnapshot(boolean present, BigInteger used, BigInteger reserved, BigInteger storedLimit,
                         BigInteger costMicrounits, Instant windowStart, Instant windowEnd) { }

    /** Only QuotaExceededException denotes a known rejection. Other failures must fail closed. */
    CompletableFuture<Reservation> reserve(String routeId, String logicalModel, String dimension, String identity,
                                           long limit, long tokens, Duration maxDuration);

    CompletableFuture<Void> settle(Reservation reservation, long actualTokens);

    /** Settles token usage and exact known cost microunits atomically within the same reservation. */
    default CompletableFuture<Void> settle(Reservation reservation, long actualTokens, long costMicrounits) {
        return settle(reservation, actualTokens);
    }

    CompletableFuture<Void> release(Reservation reservation);

    /** Reads the current UTC daily window without mutating reservations or counters. */
    default CompletableFuture<QuotaSnapshot> read(String routeId, String logicalModel, String dimension,
                                                  String identity) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException("quota snapshot unavailable"));
    }
}
