package com.pppp.argusgate.center.version;

import java.time.Instant;
import java.util.UUID;

/** Version metadata safe for list and detail responses; no canonical content or key hashes. */
public record ConfigVersionSummary(UUID id, long versionNumber, String contentSha256, String contentMd5,
                                   int routeCount, int keyCount, UUID sourceVersionId,
                                   String changeReason, String createdBy, Instant createdAt) {

    @Override
    public String toString() {
        return "ConfigVersionSummary[id=" + id + ", versionNumber=" + versionNumber + "]";
    }
}
