package com.pppp.argusgate.center.api;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class Views {

    private Views() {
    }

    public record PageView<T>(List<T> items, int page, int size, long total) {
    }

    public record VersionView(UUID versionId, long versionNumber, String contentSha256, int routeCount,
                              int keyCount, UUID sourceVersionId, Instant createdAt,
                              String changeReason, String createdBy) {
    }

    public record VersionDetailView(UUID versionId, long versionNumber, String contentSha256,
                                    int routeCount, int keyCount, UUID sourceVersionId,
                                    String changeReason, String createdBy, Instant createdAt,
                                    boolean desired, boolean confirmed, TaskView task) {
    }

    public record ValidationView(UUID versionId, long versionNumber, String contentSha256, boolean valid) {
    }

    public record TaskView(UUID taskId, long stateRevision, String status, int attemptCount,
                           String lastErrorCode) {
    }

    public record PublishAcceptedView(UUID versionId, long versionNumber, long stateRevision,
                                      TaskView task, boolean unchanged) {
    }

    public record AuditView(UUID eventId, Instant occurredAt, String actor, String action,
                            UUID versionId, UUID sourceVersionId, String result, String requestId,
                            String detailCode) {
    }

    public record PublicationView(VersionView desiredVersion, VersionView confirmedVersion,
                                  long stateRevision, TaskView task, TaskView activeTask, TaskView blockingTask,
                                  String blockingReason, String updatedBy, Instant updatedAt) {
    }
}
