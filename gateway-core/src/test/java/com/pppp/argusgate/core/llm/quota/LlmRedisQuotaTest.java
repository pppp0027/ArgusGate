package com.pppp.argusgate.core.llm.quota;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.pppp.argusgate.core.ratelimit.redis.RedisScriptExecutor;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmRedisQuotaTest {
    private final RedisModel redis = new RedisModel();
    private final Clock clock = Clock.fixed(Instant.parse("2026-01-02T23:59:59.501Z"), ZoneId.of("Asia/Shanghai"));
    private final RedisTokenQuota quota = new RedisTokenQuota(redis, clock);

    private Reservation reserve(long limit, long amount) {
        return quota.reserve("route", "logical", "OWNER", "sensitive", limit, amount, Duration.ofMinutes(1)).join();
    }

    @Test
    void utcBoundaryAndRenameIsolateKeysAndLateSettlementUsesTheOriginalWindow() {
        var original = reserve(10, 10);
        assertThat(original.key()).matches("argusgate:llm-quota:\\{[0-9a-f]{64}}");
        assertThat(original.toString()).doesNotContain(original.id(), "sensitive", "logical");
        assertThat(original.expiresAtMillis()).isEqualTo(clock.millis() + 120000);
        assertThatThrownBy(() -> reserve(10, 1)).cause().isInstanceOfSatisfying(QuotaExceededException.class,
                error -> assertThat(error.retryAfterSeconds()).isOne());
        var next = new RedisTokenQuota(redis, Clock.offset(clock, Duration.ofSeconds(1)));
        var today = next.reserve("route", "logical", "OWNER", "sensitive", 10, 10, Duration.ofSeconds(1)).join();
        var renamed = quota.reserve("route", "new", "OWNER", "sensitive", 10, 10, Duration.ofMinutes(1)).join();
        var moved = quota.reserve("new", "logical", "OWNER", "sensitive", 10, 10, Duration.ofMinutes(1)).join();
        assertThat(List.of(original.key(), today.key(), renamed.key(), moved.key())).doesNotHaveDuplicates();
        next.settle(original, 20).join();
        next.release(original).join();
        assertThat(redis.windows.get(original.key()).used).isEqualTo(20);
        assertThat(redis.windows.get(today.key()).used).isZero();
    }

    @Test
    void simultaneousAdmissionAndSettlementCannotSpendBeyondTheWindowTwice() throws Exception {
        var pool = Executors.newFixedThreadPool(12);
        try {
            var barrier = new CyclicBarrier(12);
            var calls = new ArrayList<java.util.concurrent.Future<Reservation>>();
            for (int index = 0; index < 12; index++) {
                calls.add(pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    try {
                        return reserve(50, 10);
                    } catch (java.util.concurrent.CompletionException failure) {
                        assertThat(failure.getCause()).isInstanceOf(QuotaExceededException.class);
                        return null;
                    }
                }));
            }
            List<Reservation> accepted = new ArrayList<>();
            for (var call : calls) {
                var held = call.get(6, TimeUnit.SECONDS);
                if (held != null) accepted.add(held);
            }
            assertThat(accepted).hasSize(5).doesNotHaveDuplicates();
            var window = redis.windows.get(accepted.get(0).key());
            assertThat(window.reserved()).isEqualTo(50);
            var actions = new ArrayList<CompletableFuture<Void>>();
            for (var held : accepted) {
                actions.add(CompletableFuture.runAsync(() -> quota.settle(held, 13).join(), pool));
                actions.add(CompletableFuture.runAsync(() -> quota.settle(held, 13).join(), pool));
            }
            CompletableFuture.allOf(actions.toArray(CompletableFuture[]::new)).join();
            assertThat(window.used).isEqualTo(65);
            assertThat(window.reserved()).isZero();
            assertThatThrownBy(() -> reserve(50, 1)).hasCauseInstanceOf(QuotaExceededException.class);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void expirationWinsOverLateSettlementAndReducedLimitAppliesToNewHolds() {
        var held = reserve(100, 80);
        assertThatThrownBy(() -> reserve(50, 1)).hasCauseInstanceOf(QuotaExceededException.class);
        var later = new RedisTokenQuota(redis, Clock.offset(clock, Duration.ofMinutes(2)));
        later.settle(held, 80).join();
        var window = redis.windows.get(held.key());
        assertThat(window.used).isZero();
        assertThat(window.reserved()).isZero();
    }

    @Test
    void costAccumulatesIdempotentlyAndReadReturnsSnapshotWithoutMutating() {
        var absent = quota.read("route", "logical", "OWNER", "sensitive").join();
        assertThat(absent.present()).isFalse();
        assertThat(absent.used()).isZero();
        assertThat(absent.reserved()).isZero();
        assertThat(absent.costMicrounits()).isZero();

        var held = reserve(100, 30);
        var pending = quota.read("route", "logical", "OWNER", "sensitive").join();
        assertThat(pending.present()).isTrue();
        assertThat(pending.used()).isZero();
        assertThat(pending.reserved()).hasToString("30");
        assertThat(pending.costMicrounits()).isZero();

        quota.settle(held, 25, 12345).join();
        quota.settle(held, 25, 12345).join();
        var settled = quota.read("route", "logical", "OWNER", "sensitive").join();
        assertThat(settled.present()).isTrue();
        assertThat(settled.used()).hasToString("25");
        assertThat(settled.reserved()).isZero();
        assertThat(settled.storedLimit()).hasToString("100");
        assertThat(settled.costMicrounits()).hasToString("12345");
    }

    private static final class Window {
        record Hold(long amount, long expiry) { }
        final Map<String, Hold> pending = new HashMap<>();
        long used;
        long cost;
        long limit;
        long windowEnd;
        boolean present;
        long reserved() { return pending.values().stream().mapToLong(Hold::amount).sum(); }
    }

    private static final class RedisModel implements RedisScriptExecutor {
        final Map<String, Window> windows = new HashMap<>();

        @Override
        public synchronized CompletableFuture<Object> eval(String script, List<String> keys, List<String> args) {
            assertThat(script).contains("ZRANGEBYSCORE", "HINCRBY", "PEXPIREAT", "ZREM", "addUsage", "'read'");
            assertThat(keys).containsExactly(keys.get(0), keys.get(0) + ":expiry");
            assertThat(args.toString()).doesNotContain("logical", "sensitive");
            if (args.get(0).equals("read")) {
                Window existing = windows.get(keys.get(0));
                if (existing == null || !existing.present) {
                    return CompletableFuture.completedFuture(List.of("0", "0", "0", "0", "0", "0"));
                }
                return CompletableFuture.completedFuture(List.of(
                        "1",
                        Long.toString(existing.used),
                        Long.toString(existing.reserved()),
                        Long.toString(existing.limit),
                        Long.toString(existing.windowEnd),
                        Long.toString(existing.cost)));
            }
            Window window = windows.computeIfAbsent(keys.get(0), ignored -> new Window());
            long now = Long.parseLong(args.get(1));
            String id = args.get(2);
            long tokens = Long.parseLong(args.get(3));
            window.pending.values().removeIf(hold -> hold.expiry() <= now);
            if (args.get(0).equals("finish")) {
                long costDelta = args.size() > 4 ? Long.parseLong(args.get(4)) : 0;
                if (window.pending.remove(id) != null) {
                    window.used += tokens;
                    window.cost += costDelta;
                }
                return CompletableFuture.completedFuture(List.of(1L));
            }
            long limit = Long.parseLong(args.get(4));
            long remaining = Math.max(0, limit - window.used - window.reserved());
            if (tokens > remaining) return CompletableFuture.completedFuture(List.of(0L, remaining));
            long expires = Long.parseLong(args.get(6));
            assertThat(Long.parseLong(args.get(7))).isGreaterThanOrEqualTo(expires);
            window.present = true;
            window.limit = limit;
            window.windowEnd = Long.parseLong(args.get(5));
            window.pending.put(id, new Window.Hold(tokens, expires));
            return CompletableFuture.completedFuture(List.of(1L, remaining - tokens));
        }

        public void start() { }
        public boolean isClosed() { return false; }
        public void close() { }
        public CompletableFuture<String> loadScript(String script) { throw new AssertionError(); }
        public CompletableFuture<Object> evalSha(String sha, String key, List<String> args) { throw new AssertionError(); }
    }
}
