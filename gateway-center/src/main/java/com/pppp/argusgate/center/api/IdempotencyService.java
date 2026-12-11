package com.pppp.argusgate.center.api;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Database-backed idempotency. A placeholder row is inserted inside the business transaction, so
 * a duplicate concurrent request blocks and then either returns the stored response or conflicts.
 */
@Service
public class IdempotencyService {

    public static final String CREATE_DRAFT = "CREATE_DRAFT";
    public static final String PUBLISH = "PUBLISH";
    public static final String ROLLBACK = "ROLLBACK";
    public static final String IMPORT = "IMPORT_CURRENT";

    private final JdbcTemplate jdbc;

    public IdempotencyService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Returns an existing response, or reserves a placeholder in the current transaction.
     * The caller must complete the reservation before the transaction commits.
     */
    public StoredResponse resumeOrReserve(String actor, String operation, String key, String requestHash) {
        if (key == null) {
            return null;
        }
        Stored existing = find(actor, operation, key);
        if (existing != null) {
            if (!existing.requestHash.equals(requestHash) || existing.responseStatus == 0) {
                throw ApiException.conflict("IDEMPOTENCY_CONFLICT",
                        "idempotency key was already used for a different request");
            }
            return new StoredResponse(existing.responseStatus, existing.responseBody);
        }
        try {
            jdbc.update("""
                    INSERT INTO idempotency_record (actor, operation, idempotency_key, request_hash,
                                                    response_status, response_body, created_at)
                    VALUES (?, ?, ?, ?, 0, '', ?)
                    """, actor, operation, key, requestHash, java.sql.Timestamp.from(Instant.now()));
            return null;
        } catch (DuplicateKeyException exception) {
            throw new IdempotentRetry();
        }
    }

    /**
     * Returns an already completed result without reserving anything. Used by entry points that
     * must not re-read an external system on an idempotent replay.
     */
    public StoredResponse lookupCompleted(String actor, String operation, String key, String requestHash) {
        if (key == null) {
            return null;
        }
        Stored existing = find(actor, operation, key);
        if (existing == null) {
            return null;
        }
        if (!existing.requestHash.equals(requestHash)) {
            throw ApiException.conflict("IDEMPOTENCY_CONFLICT",
                    "idempotency key was already used for a different request");
        }
        return existing.responseStatus == 0 ? null
                : new StoredResponse(existing.responseStatus, existing.responseBody);
    }

    public void complete(String actor, String operation, String key, int status, String body) {
        if (key == null) {
            return;
        }
        int updated = jdbc.update("""
                UPDATE idempotency_record SET response_status = ?, response_body = ?
                WHERE actor = ? AND operation = ? AND idempotency_key = ?
                """, status, body, actor, operation, key);
        if (updated != 1) {
            throw new IllegalStateException("idempotency reservation is missing");
        }
    }

    /** Re-reads a response after a concurrent reservation won; called in a fresh transaction. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public StoredResponse recall(String actor, String operation, String key, String requestHash) {
        Stored existing = find(actor, operation, key);
        if (existing == null || !existing.requestHash.equals(requestHash) || existing.responseStatus == 0) {
            throw ApiException.conflict("IDEMPOTENCY_CONFLICT",
                    "idempotency key was already used for a different request");
        }
        return new StoredResponse(existing.responseStatus, existing.responseBody);
    }

    /** Binds the operation, optional path target and exact HTTP body without ambiguous boundaries. */
    public static String requestHash(String operation, UUID targetVersionId, byte[] body) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            hashField(digest, operation.getBytes(StandardCharsets.UTF_8));
            digest.update((byte) (targetVersionId == null ? 0 : 1));
            if (targetVersionId != null) {
                hashField(digest, targetVersionId.toString().getBytes(StandardCharsets.UTF_8));
            }
            hashField(digest, body);
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is required by Java 17");
        }
    }

    private static void hashField(MessageDigest digest, byte[] value) {
        digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(value.length).array());
        digest.update(value);
    }

    public static String validateKey(String key) {
        if (key == null) {
            return null;
        }
        String normalized = key.trim();
        if (normalized.isEmpty() || normalized.length() > 128 || !normalized.matches("[A-Za-z0-9._:-]+")) {
            throw ApiException.badRequest("Idempotency-Key");
        }
        return normalized;
    }

    private Stored find(String actor, String operation, String key) {
        return jdbc.query("""
                SELECT request_hash, response_status, response_body FROM idempotency_record
                WHERE actor = ? AND operation = ? AND idempotency_key = ?
                """, (rs, rowNum) -> new Stored(rs.getString("request_hash"),
                rs.getInt("response_status"), rs.getString("response_body")),
                actor, operation, key).stream().findFirst().orElse(null);
    }

    private record Stored(String requestHash, int responseStatus, String responseBody) {
    }

    /** Signals that another transaction reserved the same key; the caller retries by recall. */
    public static final class IdempotentRetry extends RuntimeException {
        public IdempotentRetry() {
            super("idempotent request is already in progress");
        }
    }
}
