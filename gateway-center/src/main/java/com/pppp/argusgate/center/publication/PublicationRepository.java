package com.pppp.argusgate.center.publication;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Persistence for the singleton publication state and outbox. Every state transition that can
 * authorize or recover a remote write first locks the singleton row, which serializes workers
 * for the single Nacos target.
 */
@Repository
public class PublicationRepository {

    private final JdbcTemplate jdbc;

    public PublicationRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public PublicationState lockState() {
        return jdbc.query("""
                SELECT desired_version_id, desired_outbox_id, confirmed_version_id, confirmed_nacos_md5,
                       active_outbox_id, state_revision, updated_by, updated_at
                FROM publication_state WHERE id = 1 FOR UPDATE
                """, (rs, rowNum) -> mapState(rs)).stream().findFirst()
                .orElseThrow(() -> new IllegalStateException("publication state is not initialized"));
    }

    public PublicationState readState() {
        return jdbc.query("""
                SELECT desired_version_id, desired_outbox_id, confirmed_version_id, confirmed_nacos_md5,
                       active_outbox_id, state_revision, updated_by, updated_at
                FROM publication_state WHERE id = 1
                """, (rs, rowNum) -> mapState(rs)).stream().findFirst()
                .orElseThrow(() -> new IllegalStateException("publication state is not initialized"));
    }

    private static PublicationState mapState(ResultSet rs) throws SQLException {
        return new PublicationState(
                nullUuid(rs.getString("desired_version_id")),
                nullUuid(rs.getString("desired_outbox_id")),
                nullUuid(rs.getString("confirmed_version_id")),
                rs.getString("confirmed_nacos_md5"),
                nullUuid(rs.getString("active_outbox_id")),
                rs.getLong("state_revision"),
                rs.getString("updated_by"),
                rs.getTimestamp("updated_at").toInstant());
    }

    public void updateState(PublicationState state) {
        jdbc.update("""
                UPDATE publication_state
                SET desired_version_id = ?, desired_outbox_id = ?, confirmed_version_id = ?,
                    confirmed_nacos_md5 = ?, active_outbox_id = ?, state_revision = ?,
                    updated_by = ?, updated_at = ?
                WHERE id = 1
                """, uuid(state.desiredVersionId()), uuid(state.desiredOutboxId()),
                uuid(state.confirmedVersionId()), state.confirmedNacosMd5(),
                uuid(state.activeOutboxId()), state.stateRevision(), state.updatedBy(),
                Timestamp.from(state.updatedAt()));
    }

    public void insertOutbox(PublishOutbox task) {
        jdbc.update("""
                INSERT INTO publish_outbox (id, version_id, state_revision, previous_confirmed_version_id,
                                            cas_base_md5, write_intent_at, recovery_required, status,
                                            attempt_count, next_attempt_at, lease_owner, lease_until,
                                            lease_token, last_error_code, created_at, updated_at, completed_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, task.id().toString(), task.versionId().toString(), task.stateRevision(),
                uuid(task.previousConfirmedVersionId()), task.casBaseMd5(),
                timestamp(task.writeIntentAt()), task.recoveryRequired(), task.status().name(),
                task.attemptCount(), Timestamp.from(task.nextAttemptAt()), task.leaseOwner(),
                timestamp(task.leaseUntil()), uuid(task.leaseToken()), task.lastErrorCode(),
                Timestamp.from(task.createdAt()), Timestamp.from(task.updatedAt()),
                timestamp(task.completedAt()));
    }

    public Optional<PublishOutbox> findOutbox(UUID id) {
        return jdbc.query("SELECT * FROM publish_outbox WHERE id = ?",
                (rs, rowNum) -> map(rs), id.toString()).stream().findFirst();
    }

    public Optional<PublishOutbox> lockOutbox(UUID id) {
        return jdbc.query("SELECT * FROM publish_outbox WHERE id = ? FOR UPDATE",
                (rs, rowNum) -> map(rs), id.toString()).stream().findFirst();
    }

    public Optional<PublishOutbox> lockOldestDue(Instant now) {
        return jdbc.query("""
                SELECT * FROM publish_outbox
                WHERE status IN ('PENDING', 'PUBLISHING') AND next_attempt_at <= ?
                ORDER BY created_at ASC, id ASC
                LIMIT 1 FOR UPDATE
                """, (rs, rowNum) -> map(rs), Timestamp.from(now)).stream().findFirst();
    }

    public Optional<PublishOutbox> findLatestForVersion(UUID versionId) {
        return jdbc.query("""
                SELECT * FROM publish_outbox WHERE version_id = ?
                ORDER BY created_at DESC, id DESC LIMIT 1
                """, (rs, rowNum) -> map(rs), versionId.toString()).stream().findFirst();
    }

    public boolean hasUnfinishedForVersion(UUID versionId) {
        Long count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM publish_outbox
                WHERE version_id = ? AND status IN ('PENDING', 'PUBLISHING')
                """, Long.class, versionId.toString());
        return count != null && count > 0;
    }

    public List<PublishOutbox> lockPendingExcept(UUID taskId) {
        return jdbc.query("""
                SELECT * FROM publish_outbox
                WHERE status = 'PENDING' AND id <> ?
                ORDER BY created_at ASC, id ASC FOR UPDATE
                """, (rs, rowNum) -> map(rs), taskId.toString());
    }

    /**
     * Applies a worker result only while the caller still holds the lease it was granted.
     *
     * @return true when the row was updated; false means the result belongs to a stale worker
     */
    public boolean updateOutboxFenced(PublishOutbox task, UUID expectedLeaseToken) {
        if (expectedLeaseToken == null) {
            return false;
        }
        return jdbc.update("""
                UPDATE publish_outbox
                SET recovery_required = ?, status = ?, attempt_count = ?, next_attempt_at = ?,
                    lease_owner = ?, lease_until = ?, lease_token = ?, last_error_code = ?,
                    updated_at = ?, completed_at = ?
                WHERE id = ? AND lease_token = ? AND state_revision = ?
                  AND status IN ('PENDING', 'PUBLISHING')
                """, task.recoveryRequired(), task.status().name(), task.attemptCount(),
                Timestamp.from(task.nextAttemptAt()), task.leaseOwner(), timestamp(task.leaseUntil()),
                uuid(task.leaseToken()), task.lastErrorCode(), Timestamp.from(task.updatedAt()),
                timestamp(task.completedAt()), task.id().toString(), expectedLeaseToken.toString(),
                task.stateRevision()) == 1;
    }

    public void updateOutbox(PublishOutbox task) {
        jdbc.update("""
                UPDATE publish_outbox
                SET previous_confirmed_version_id = ?, cas_base_md5 = ?, write_intent_at = ?,
                    recovery_required = ?, status = ?, attempt_count = ?, next_attempt_at = ?,
                    lease_owner = ?, lease_until = ?, lease_token = ?, last_error_code = ?,
                    updated_at = ?, completed_at = ?
                WHERE id = ?
                """, uuid(task.previousConfirmedVersionId()), task.casBaseMd5(),
                timestamp(task.writeIntentAt()), task.recoveryRequired(), task.status().name(),
                task.attemptCount(), Timestamp.from(task.nextAttemptAt()), task.leaseOwner(),
                timestamp(task.leaseUntil()), uuid(task.leaseToken()), task.lastErrorCode(),
                Timestamp.from(task.updatedAt()), timestamp(task.completedAt()), task.id().toString());
    }

    public List<PublishOutbox> findAllForVersion(UUID versionId) {
        return jdbc.query("SELECT * FROM publish_outbox WHERE version_id = ? ORDER BY created_at ASC",
                (rs, rowNum) -> map(rs), versionId.toString());
    }

    public long countUnfinished() {
        Long count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM publish_outbox WHERE status IN ('PENDING', 'PUBLISHING')
                """, Long.class);
        return count == null ? 0 : count;
    }

    /** Counts tasks that still block a new write: unfinished or an unresolved write intent. */
    public long countUnresolved() {
        Long count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM publish_outbox
                WHERE status IN ('PENDING', 'PUBLISHING')
                   OR (status = 'FAILED' AND recovery_required = TRUE)
                """, Long.class);
        return count == null ? 0 : count;
    }

    private static PublishOutbox map(ResultSet rs) throws SQLException {
        return new PublishOutbox(
                UUID.fromString(rs.getString("id")),
                UUID.fromString(rs.getString("version_id")),
                rs.getLong("state_revision"),
                nullUuid(rs.getString("previous_confirmed_version_id")),
                rs.getString("cas_base_md5"),
                instant(rs, "write_intent_at"),
                rs.getBoolean("recovery_required"),
                PublishOutbox.Status.valueOf(rs.getString("status")),
                rs.getInt("attempt_count"),
                rs.getTimestamp("next_attempt_at").toInstant(),
                rs.getString("lease_owner"),
                instant(rs, "lease_until"),
                nullUuid(rs.getString("lease_token")),
                rs.getString("last_error_code"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant(),
                instant(rs, "completed_at"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    private static Timestamp timestamp(Instant value) {
        return value == null ? null : Timestamp.from(value);
    }

    private static String uuid(UUID value) {
        return value == null ? null : value.toString();
    }

    private static UUID nullUuid(String value) {
        return value == null ? null : UUID.fromString(value);
    }
}
