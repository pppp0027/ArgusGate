package com.pppp.argusgate.core.management;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AccessLogBufferTest {

    @Test
    void evictsOldestWhenFullAndFiltersNewestFirst() {
        Instant base = Instant.parse("2026-12-19T08:00:00Z");
        Clock clock = Clock.fixed(base.plusSeconds(10), ZoneOffset.UTC);
        AccessLogBuffer buffer = new AccessLogBuffer(3, Duration.ofMinutes(30), clock);

        buffer.record(entry(base.plusSeconds(1), "t-1", "route-a", "200"));
        buffer.record(entry(base.plusSeconds(2), "t-2", "route-b", "429"));
        buffer.record(entry(base.plusSeconds(3), "t-3", "route-a", "429"));
        buffer.record(entry(base.plusSeconds(4), "t-4", "route-a", "200"));

        var all = buffer.query(new AccessLogBuffer.Query(null, null, null, null, null, 1, 10));
        assertThat(all.total()).isEqualTo(3);
        assertThat(all.capacity()).isEqualTo(3);
        assertThat(all.retentionSeconds()).isEqualTo(1800);
        assertThat(all.items()).extracting(AccessLogEntry::traceId).containsExactly("t-4", "t-3", "t-2");

        var byTrace = buffer.query(new AccessLogBuffer.Query("t-1", null, null, null, null, 1, 10));
        assertThat(byTrace.total()).isZero();
        assertThat(byTrace.items()).isEmpty();

        var filtered = buffer.query(new AccessLogBuffer.Query(null, "route-a", "429",
                base.plusSeconds(2), base.plusSeconds(4), 1, 10));
        assertThat(filtered.items()).extracting(AccessLogEntry::traceId).containsExactly("t-3");

        var paged = buffer.query(new AccessLogBuffer.Query(null, null, null, null, null, 2, 2));
        assertThat(paged.total()).isEqualTo(3);
        assertThat(paged.items()).extracting(AccessLogEntry::traceId).containsExactly("t-2");
    }

    @Test
    void dropsEntriesPastRetentionAndValidatesBounds() throws Exception {
        Instant now = Instant.parse("2026-12-19T09:00:00Z");
        AccessLogBuffer buffer = new AccessLogBuffer(5, Duration.ofMinutes(5), Clock.fixed(now, ZoneOffset.UTC));
        buffer.record(entry(now.minus(Duration.ofMinutes(6)), "expired", "demo", "200"));
        buffer.record(entry(now.minus(Duration.ofMinutes(1)), "fresh", "demo", "200"));

        var page = buffer.query(new AccessLogBuffer.Query(null, null, null, null, null, 1, 5));
        assertThat(page.items()).extracting(AccessLogEntry::traceId).containsExactly("fresh");

        String json = new ObjectMapper().registerModule(new JavaTimeModule()).writeValueAsString(page);
        assertThat(json).doesNotContain("owner", "clientIp", "apiKeyId", "keyHash");

        assertThatThrownBy(() -> new AccessLogBuffer.Query(null, null, null, null, null, 0, 10))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AccessLogBuffer.Query(null, null, null, null, null, 1, 101))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AccessLogBuffer.Query(null, null, null, now, now.minusSeconds(1), 1, 10))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static AccessLogEntry entry(Instant timestamp, String traceId, String routeId, String status) {
        return new AccessLogEntry(timestamp, traceId, 1, "GET", "/api/echo", routeId,
                "-", "-", 0, "disabled", "none", status, 5, "abc123def456", "-", "-",
                "allowed", "ROUTE", "9", "none", "-", false, "success", null);
    }
}
