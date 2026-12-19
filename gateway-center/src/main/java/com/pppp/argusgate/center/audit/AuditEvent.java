package com.pppp.argusgate.center.audit;

import java.time.Instant;
import java.util.UUID;

/** Append-only audit event; detail is a safe classification or field path, never content. */
public record AuditEvent(UUID id, Instant occurredAt, String actor, String action, UUID versionId,
                         UUID sourceVersionId, String result, String requestId, String detailCode) {

    public static final String CREATE_DRAFT = "CREATE_DRAFT";
    public static final String VALIDATE = "VALIDATE";
    public static final String PUBLISH_REQUESTED = "PUBLISH_REQUESTED";
    public static final String PUBLISH_SUCCEEDED = "PUBLISH_SUCCEEDED";
    public static final String PUBLISH_FAILED = "PUBLISH_FAILED";
    public static final String PUBLISH_SUPERSEDED = "PUBLISH_SUPERSEDED";
    public static final String ROLLBACK_REQUESTED = "ROLLBACK_REQUESTED";
    public static final String IMPORT_CURRENT = "IMPORT_CURRENT";
    public static final String LOGIN = "LOGIN";
    public static final String LOGOUT = "LOGOUT";
    public static final String SECURITY_REJECTED = "SECURITY_REJECTED";

    public static final String SUCCEEDED = "SUCCEEDED";
    public static final String REJECTED = "REJECTED";
    public static final String FAILED = "FAILED";
    public static final String CONFLICT = "CONFLICT";

    public AuditEvent {
        if (id == null || occurredAt == null || actor == null || action == null
                || result == null || requestId == null) {
            throw new IllegalArgumentException("audit event is incomplete");
        }
    }

    @Override
    public String toString() {
        return "AuditEvent[id=" + id + ", action=" + action + ", result=" + result + "]";
    }
}
