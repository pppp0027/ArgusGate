package com.pppp.argusgate.core.management;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Bounded concurrent ring buffer retaining redacted access-log entries for management queries.
 * Oldest entries are overwritten when capacity is reached, and entries past retention are hidden
 * and dropped during reads/writes.
 */
public final class AccessLogBuffer {

    public static final int DEFAULT_CAPACITY = 1000;
    public static final Duration DEFAULT_RETENTION = Duration.ofMinutes(30);
    public static final int DEFAULT_PAGE_SIZE = 50;
    public static final int MAX_PAGE_SIZE = 100;

    public record Query(String traceId, String routeId, String status, Instant from, Instant to, int page, int size) {
        public Query {
            if (page < 1 || size < 1 || size > MAX_PAGE_SIZE) {
                throw new IllegalArgumentException("invalid pagination");
            }
            if (from != null && to != null && from.isAfter(to)) {
                throw new IllegalArgumentException("from must not be after to");
            }
        }
    }

    public record Page(List<AccessLogEntry> items, int total, int page, int size,
                       int capacity, long retentionSeconds) { }

    private final AccessLogEntry[] ring;
    private final Duration retention;
    private final Clock clock;
    private int writeIndex;
    private int count;

    public AccessLogBuffer() {
        this(DEFAULT_CAPACITY, DEFAULT_RETENTION, Clock.systemUTC());
    }

    public AccessLogBuffer(int capacity, Duration retention, Clock clock) {
        if (capacity < 1) {
            throw new IllegalArgumentException("capacity must be positive");
        }
        if (retention == null || retention.isZero() || retention.isNegative()) {
            throw new IllegalArgumentException("retention must be positive");
        }
        this.ring = new AccessLogEntry[capacity];
        this.retention = retention;
        this.clock = Objects.requireNonNull(clock);
    }

    public int capacity() {
        return ring.length;
    }

    public Duration retention() {
        return retention;
    }

    public synchronized void record(AccessLogEntry entry) {
        if (entry == null) {
            return;
        }
        ring[writeIndex] = entry;
        writeIndex = (writeIndex + 1) % ring.length;
        if (count < ring.length) {
            count++;
        }
    }

    /** Returns matching entries ordered newest-first without exposing mutable internal storage. */
    public synchronized Page query(Query query) {
        Objects.requireNonNull(query);
        Instant cutoff = clock.instant().minus(retention);
        List<AccessLogEntry> matched = new ArrayList<>();
        for (int offset = 1; offset <= count; offset++) {
            int index = (writeIndex - offset + ring.length) % ring.length;
            AccessLogEntry entry = ring[index];
            if (entry == null) {
                continue;
            }
            if (entry.timestamp().isBefore(cutoff)) {
                ring[index] = null;
                continue;
            }
            if (matches(entry, query)) {
                matched.add(entry);
            }
        }
        int total = matched.size();
        int fromIndex = Math.min((query.page() - 1) * query.size(), total);
        int toIndex = Math.min(fromIndex + query.size(), total);
        return new Page(List.copyOf(matched.subList(fromIndex, toIndex)), total,
                query.page(), query.size(), ring.length, retention.toSeconds());
    }

    private static boolean matches(AccessLogEntry entry, Query query) {
        if (notBlank(query.traceId()) && !query.traceId().equals(entry.traceId())) {
            return false;
        }
        if (notBlank(query.routeId()) && !query.routeId().equals(entry.routeId())) {
            return false;
        }
        if (notBlank(query.status()) && !query.status().equals(entry.status())) {
            return false;
        }
        if (query.from() != null && entry.timestamp().isBefore(query.from())) {
            return false;
        }
        return query.to() == null || !entry.timestamp().isAfter(query.to());
    }

    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }
}
