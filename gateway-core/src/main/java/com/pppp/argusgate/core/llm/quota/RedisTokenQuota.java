package com.pppp.argusgate.core.llm.quota;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import com.pppp.argusgate.core.ratelimit.redis.RedisScriptExecutor;

/** Maps one quota operation to one asynchronous Redis script execution. */
public final class RedisTokenQuota implements TokenQuota {

    private static final String SCRIPT = loadScript();
    private static final Duration MAX_DURATION = Duration.ofHours(1);
    private static final long GRACE_MILLIS = Duration.ofMinutes(1).toMillis();
    private static final long MAX_EXACT_INTEGER = (1L << 53) - 1;

    private final RedisScriptExecutor executor;
    private final Clock clock;

    public RedisTokenQuota(RedisScriptExecutor executor, Clock clock) {
        this.executor = Objects.requireNonNull(executor);
        this.clock = Objects.requireNonNull(clock);
    }

    @Override
    public CompletableFuture<Reservation> reserve(String routeId, String logicalModel, String dimension, String identity,
                                                  long limit, long tokens, Duration maxDuration) {
        if (limit <= 0 || limit > MAX_EXACT_INTEGER || tokens <= 0 || maxDuration == null
                || maxDuration.isZero() || maxDuration.isNegative() || maxDuration.compareTo(MAX_DURATION) > 0) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("invalid quota reservation"));
        }
        Instant now = clock.instant();
        Instant start = now.truncatedTo(ChronoUnit.DAYS);
        long end = start.plus(1, ChronoUnit.DAYS).toEpochMilli();
        long expires = now.plus(maxDuration).toEpochMilli() + GRACE_MILLIS;
        // A later request with a shorter deadline cannot shorten the life of either window key.
        long retainUntil = end + MAX_DURATION.toMillis() + GRACE_MILLIS;
        String key = key(routeId, logicalModel, dimension, identity, start.toEpochMilli());
        String id = UUID.randomUUID().toString();
        return execute(key, List.of("reserve", Long.toString(now.toEpochMilli()), id, Long.toString(tokens),
                Long.toString(limit), Long.toString(end), Long.toString(expires), Long.toString(retainUntil)))
                .thenApply(raw -> {
                    if (!(raw instanceof List<?> reply) || reply.size() != 2
                            || !(reply.get(0) instanceof Long accepted) || !(reply.get(1) instanceof Long remaining)
                            || remaining < 0 || remaining > limit) {
                        throw failure();
                    }
                    if (accepted == 0 && remaining < tokens) {
                        throw new QuotaExceededException((end - now.toEpochMilli() + 999) / 1000);
                    }
                    if (accepted != 1 || tokens > limit - remaining) {
                        throw failure();
                    }
                    return new Reservation(key, id, tokens, expires);
                });
    }

    @Override
    public CompletableFuture<Void> settle(Reservation reservation, long actualTokens) {
        return settle(reservation, actualTokens, 0);
    }

    @Override
    public CompletableFuture<Void> settle(Reservation reservation, long actualTokens, long costMicrounits) {
        if (actualTokens < 0 || costMicrounits < 0) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("invalid quota settlement"));
        }
        return execute(reservation.key(), List.of("finish", Long.toString(clock.millis()),
                reservation.id(), Long.toString(actualTokens), Long.toString(costMicrounits))).thenApply(raw -> {
            if (!List.of(1L).equals(raw)) {
                throw failure();
            }
            return null;
        });
    }

    @Override
    public CompletableFuture<Void> release(Reservation reservation) {
        return settle(reservation, 0, 0);
    }

    @Override
    public CompletableFuture<QuotaSnapshot> read(String routeId, String logicalModel, String dimension,
                                                 String identity) {
        if (routeId == null || routeId.isBlank() || logicalModel == null || logicalModel.isBlank()
                || dimension == null || dimension.isBlank() || identity == null || identity.isBlank()) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("invalid quota lookup"));
        }
        Instant now = clock.instant();
        Instant start = now.truncatedTo(ChronoUnit.DAYS);
        Instant end = start.plus(1, ChronoUnit.DAYS);
        String key = key(routeId, logicalModel, dimension, identity, start.toEpochMilli());
        return execute(key, List.of("read", Long.toString(now.toEpochMilli()))).thenApply(raw -> {
            if (!(raw instanceof List<?> reply) || reply.size() != 6) {
                throw failure();
            }
            boolean present = "1".equals(decimalString(reply.get(0)));
            BigInteger used = parseDecimal(reply.get(1));
            BigInteger reserved = parseDecimal(reply.get(2));
            BigInteger storedLimit = parseDecimal(reply.get(3));
            long storedEnd = parseDecimal(reply.get(4)).longValueExact();
            BigInteger cost = parseDecimal(reply.get(5));
            Instant effectiveEnd = present && storedEnd > 0 ? Instant.ofEpochMilli(storedEnd) : end;
            return new QuotaSnapshot(present, used, reserved, storedLimit, cost, start, effectiveEnd);
        });
    }

    private static String decimalString(Object raw) {
        if (raw instanceof String text && !text.isEmpty()) {
            return text;
        }
        if (raw instanceof Number number) {
            return Long.toString(number.longValue());
        }
        throw failure();
    }

    private static BigInteger parseDecimal(Object raw) {
        String text = decimalString(raw);
        try {
            BigInteger value = new BigInteger(text);
            if (value.signum() < 0) {
                throw failure();
            }
            return value;
        } catch (NumberFormatException error) {
            throw failure();
        }
    }

    private CompletableFuture<Object> execute(String key, List<String> arguments) {
        try {
            return executor.eval(SCRIPT, List.of(key, key + ":expiry"), arguments).exceptionally(error -> {
                // Redis errors may include command arguments or connection details.
                throw failure();
            });
        } catch (RuntimeException error) {
            return CompletableFuture.failedFuture(failure());
        }
    }

    private static IllegalStateException failure() {
        return new IllegalStateException("Redis token quota operation failed");
    }

    private static String key(String route, String model, String dimension, String identity, long start) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String part : List.of(route, model, dimension, identity, Long.toString(start))) {
                byte[] bytes = part.getBytes(StandardCharsets.UTF_8);
                digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
                digest.update(bytes);
            }
            return "argusgate:llm-quota:{" + HexFormat.of().formatHex(digest.digest()) + "}";
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 unavailable", error);
        }
    }

    private static String loadScript() {
        try (InputStream input = RedisTokenQuota.class.getResourceAsStream("/llm/token-quota-v1.lua")) {
            if (input == null) {
                throw new IllegalStateException("missing token quota script");
            }
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException error) {
            throw new IllegalStateException("cannot load token quota script", error);
        }
    }
}
