package com.pppp.argusgate.center.publication;

import java.time.Instant;
import java.util.UUID;

/** A recoverable publication task. Terminal statuses do not necessarily resolve remote writes. */
public record PublishOutbox(UUID id, UUID versionId, long stateRevision, UUID previousConfirmedVersionId,
                            String casBaseMd5, Instant writeIntentAt, boolean recoveryRequired,
                            Status status, int attemptCount, Instant nextAttemptAt, String leaseOwner,
                            Instant leaseUntil, UUID leaseToken, String lastErrorCode,
                            Instant createdAt, Instant updatedAt, Instant completedAt) {

    public enum Status {
        PENDING, PUBLISHING, PUBLISHED, FAILED, CONFLICT, SUPERSEDED;

        public boolean terminal() {
            return this == PUBLISHED || this == FAILED || this == CONFLICT || this == SUPERSEDED;
        }
    }

    public PublishOutbox {
        if (id == null || versionId == null || stateRevision < 1 || status == null
                || attemptCount < 0 || nextAttemptAt == null || createdAt == null || updatedAt == null) {
            throw new IllegalArgumentException("publish task is incomplete");
        }
    }

    public boolean leaseActive(Instant now) {
        return leaseToken != null && leaseUntil != null && leaseUntil.isAfter(now);
    }

    public PublishOutbox withLease(String owner, Instant until, UUID token, int attempts, Instant now) {
        return new PublishOutbox(id, versionId, stateRevision, previousConfirmedVersionId, casBaseMd5,
                writeIntentAt, recoveryRequired, Status.PUBLISHING, attempts, nextAttemptAt, owner, until,
                token, lastErrorCode, createdAt, now, completedAt);
    }

    /** Starts a new bounded recovery round for an explicitly re-published terminal task. */
    public PublishOutbox withRecoveryRound(Instant now) {
        return new PublishOutbox(id, versionId, stateRevision, previousConfirmedVersionId, casBaseMd5,
                writeIntentAt, recoveryRequired, Status.PENDING, 0, now, null, null, null,
                lastErrorCode, createdAt, now, null);
    }

    public PublishOutbox withStatus(Status next, String error, Instant nextAttempt, Instant now) {
        return new PublishOutbox(id, versionId, stateRevision, previousConfirmedVersionId, casBaseMd5,
                writeIntentAt, recoveryRequired, next, attemptCount, nextAttempt, null, null, null,
                error, createdAt, now, next == Status.PUBLISHED || next == Status.CONFLICT
                || next == Status.SUPERSEDED ? now : completedAt);
    }

    public PublishOutbox withRecoveryRequired(boolean required) {
        return new PublishOutbox(id, versionId, stateRevision, previousConfirmedVersionId, casBaseMd5,
                writeIntentAt, required, status, attemptCount, nextAttemptAt, leaseOwner, leaseUntil,
                leaseToken, lastErrorCode, createdAt, updatedAt, completedAt);
    }

    @Override
    public String toString() {
        return "PublishOutbox[id=" + id + ", versionId=" + versionId + ", stateRevision=" + stateRevision
                + ", status=" + status + ", attempts=" + attemptCount + ", recoveryRequired=" + recoveryRequired + "]";
    }
}
