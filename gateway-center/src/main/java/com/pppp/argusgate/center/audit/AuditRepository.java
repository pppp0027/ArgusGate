package com.pppp.argusgate.center.audit;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class AuditRepository {

    private final JdbcTemplate jdbc;

    public AuditRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void append(UUID id, Instant occurredAt, String actor, String action, UUID versionId,
                       UUID sourceVersionId, String result, String requestId, String detailCode) {
        jdbc.update("""
                INSERT INTO audit_event (id, occurred_at, actor, action, version_id, source_version_id,
                                         result, request_id, detail_code)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, id.toString(), java.sql.Timestamp.from(occurredAt), actor, action,
                versionId == null ? null : versionId.toString(),
                sourceVersionId == null ? null : sourceVersionId.toString(),
                result, requestId, detailCode);
    }

    public List<AuditEvent> page(long offset, int limit) {
        return page(offset, limit, null, null);
    }

    private static final String FILTER = """
            WHERE (? = '' OR action = ?)
              AND (? = '' OR version_id = ? OR source_version_id = ?)
            """;

    public List<AuditEvent> page(long offset, int limit, String action, UUID versionId) {
        String version = versionId == null ? "" : versionId.toString();
        String operation = action == null ? "" : action;
        return jdbc.query("""
                SELECT id, occurred_at, actor, action, version_id, source_version_id, result, request_id,
                       detail_code
                FROM audit_event
                """ + FILTER + """
                ORDER BY occurred_at DESC, id DESC
                LIMIT ? OFFSET ?
                """, (rs, rowNum) -> new AuditEvent(
                UUID.fromString(rs.getString("id")),
                rs.getTimestamp("occurred_at").toInstant(),
                rs.getString("actor"), rs.getString("action"),
                nullUuid(rs.getString("version_id")), nullUuid(rs.getString("source_version_id")),
                rs.getString("result"), rs.getString("request_id"), rs.getString("detail_code")),
                operation, operation, version, version, version, limit, offset);
    }

    public long count(String action, UUID versionId) {
        String version = versionId == null ? "" : versionId.toString();
        String operation = action == null ? "" : action;
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM audit_event " + FILTER, Long.class,
                operation, operation, version, version, version);
        return count == null ? 0 : count;
    }

    private static UUID nullUuid(String value) {
        return value == null ? null : UUID.fromString(value);
    }
}
