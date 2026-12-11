package com.pppp.argusgate.center.version;

import java.time.Instant;
import java.util.UUID;

/** Immutable canonical configuration version. Content is never modified after insert. */
public record ConfigVersion(UUID id, long versionNumber, String content, String contentSha256,
                            String contentMd5, int routeCount, int keyCount, UUID sourceVersionId,
                            String changeReason, String createdBy, Instant createdAt) {

    public ConfigVersion {
        if (id == null || versionNumber < 1 || content == null || content.isBlank()) {
            throw new IllegalArgumentException("configuration version is incomplete");
        }
        if (contentSha256 == null || !contentSha256.matches("[0-9a-f]{64}")
                || contentMd5 == null || !contentMd5.matches("[0-9a-f]{32}")) {
            throw new IllegalArgumentException("configuration version hashes are invalid");
        }
        if (routeCount < 0 || keyCount < 0) {
            throw new IllegalArgumentException("configuration version counts must not be negative");
        }
        if (createdAt == null || createdBy == null || changeReason == null) {
            throw new IllegalArgumentException("configuration version metadata is incomplete");
        }
    }

    public ConfigVersionSummary summary() {
        return new ConfigVersionSummary(id, versionNumber, contentSha256, contentMd5, routeCount, keyCount,
                sourceVersionId, changeReason, createdBy, createdAt);
    }

    @Override
    public String toString() {
        return "ConfigVersion[id=" + id + ", versionNumber=" + versionNumber
                + ", routeCount=" + routeCount + ", keyCount=" + keyCount + "]";
    }
}
