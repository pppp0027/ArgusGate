package com.pppp.argusgate.center.version;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class ConfigVersionRepository {

    private final JdbcTemplate jdbc;

    public ConfigVersionRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Locks the singleton sequence row so version numbers are allocated in commit order. */
    public long allocateVersionNumber() {
        Long next = jdbc.queryForObject(
                "SELECT next_version_number FROM version_sequence WHERE id = 1 FOR UPDATE", Long.class);
        if (next == null) {
            throw new IllegalStateException("version sequence is not initialized");
        }
        jdbc.update("UPDATE version_sequence SET next_version_number = ? WHERE id = 1", next + 1);
        return next;
    }

    public void insert(ConfigVersion version) {
        jdbc.update("""
                INSERT INTO config_version (id, version_number, content, content_sha256, content_md5,
                                            route_count, api_key_count, source_version_id, change_reason,
                                            created_by, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, version.id().toString(), version.versionNumber(), version.content(),
                version.contentSha256(), version.contentMd5(), version.routeCount(), version.keyCount(),
                version.sourceVersionId() == null ? null : version.sourceVersionId().toString(),
                version.changeReason(), version.createdBy(), Timestamp.from(version.createdAt()));
    }

    public Optional<ConfigVersion> findById(UUID id) {
        return jdbc.query("""
                SELECT id, version_number, content, content_sha256, content_md5, route_count, api_key_count,
                       source_version_id, change_reason, created_by, created_at
                FROM config_version WHERE id = ?
                """, (rs, rowNum) -> map(rs), id.toString()).stream().findFirst();
    }

    public Optional<ConfigVersionSummary> findSummary(UUID id) {
        return jdbc.query("""
                SELECT id, version_number, content_sha256, content_md5, route_count, api_key_count,
                       source_version_id, change_reason, created_by, created_at
                FROM config_version WHERE id = ?
                """, (rs, rowNum) -> mapSummary(rs), id.toString()).stream().findFirst();
    }

    public List<ConfigVersionSummary> page(long offset, int limit) {
        return jdbc.query("""
                SELECT id, version_number, content_sha256, content_md5, route_count, api_key_count,
                       source_version_id, change_reason, created_by, created_at
                FROM config_version
                ORDER BY version_number DESC
                LIMIT ? OFFSET ?
                """, (rs, rowNum) -> mapSummary(rs), limit, offset);
    }

    public long count() {
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM config_version", Long.class);
        return count == null ? 0 : count;
    }

    private static ConfigVersion map(ResultSet rs) throws SQLException {
        return new ConfigVersion(
                UUID.fromString(rs.getString("id")),
                rs.getLong("version_number"),
                rs.getString("content"),
                rs.getString("content_sha256"),
                rs.getString("content_md5"),
                rs.getInt("route_count"),
                rs.getInt("api_key_count"),
                nullUuid(rs.getString("source_version_id")),
                rs.getString("change_reason"),
                rs.getString("created_by"),
                rs.getTimestamp("created_at").toInstant());
    }

    private static ConfigVersionSummary mapSummary(ResultSet rs) throws SQLException {
        return new ConfigVersionSummary(
                UUID.fromString(rs.getString("id")),
                rs.getLong("version_number"),
                rs.getString("content_sha256"),
                rs.getString("content_md5"),
                rs.getInt("route_count"),
                rs.getInt("api_key_count"),
                nullUuid(rs.getString("source_version_id")),
                rs.getString("change_reason"),
                rs.getString("created_by"),
                rs.getTimestamp("created_at").toInstant());
    }

    private static UUID nullUuid(String value) {
        return value == null ? null : UUID.fromString(value);
    }
}
