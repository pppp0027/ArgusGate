package com.pppp.argusgate.center.publication;

import com.pppp.argusgate.center.api.Views.PublicationView;
import com.pppp.argusgate.center.api.Views.VersionDetailView;
import com.pppp.argusgate.center.api.Views.VersionView;
import com.pppp.argusgate.center.version.ConfigVersionRepository;
import com.pppp.argusgate.center.version.ConfigVersionSummary;
import com.pppp.argusgate.center.version.VersionService;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

import com.pppp.argusgate.center.api.ApiException;

/** Read-only publication status assembled from the singleton state and its tasks. */
@Service
public class PublicationStatusService {

    private final PublicationRepository publication;
    private final ConfigVersionRepository versions;

    public PublicationStatusService(PublicationRepository publication, ConfigVersionRepository versions) {
        this.publication = publication;
        this.versions = versions;
    }

    public PublicationView view() {
        try {
            PublicationState state = publication.readState();
            PublishOutbox task = state.desiredOutboxId() == null ? null
                    : publication.findOutbox(state.desiredOutboxId()).orElse(null);
            PublishOutbox active = state.activeOutboxId() == null ? null
                    : publication.findOutbox(state.activeOutboxId()).orElse(null);
            PublishOutbox blocking = null;
            String blockingReason = null;
            if (active != null && !active.id().equals(state.desiredOutboxId())
                    && (!active.status().terminal() || active.recoveryRequired())) {
                blocking = active;
                blockingReason = active.recoveryRequired()
                        ? "PREDECESSOR_RESULT_UNKNOWN" : "PRECEDING_PUBLICATION_IN_PROGRESS";
            }
            return new PublicationView(versionView(state.desiredVersionId()),
                    versionView(state.confirmedVersionId()), state.stateRevision(),
                    PublicationService.taskView(task), PublicationService.taskView(blocking),
                    blockingReason, state.updatedBy(), state.updatedAt());
        } catch (DataAccessException exception) {
            throw ApiException.infrastructure();
        }
    }

    private VersionView versionView(java.util.UUID versionId) {
        if (versionId == null) {
            return null;
        }
        return versions.findSummary(versionId).map(VersionService::versionView)
                .orElseThrow(() -> ApiException.notFound("VERSION_NOT_FOUND"));
    }

    public VersionDetailView versionDetail(ConfigVersionSummary summary) {
        try {
            PublicationState state = publication.readState();
            PublishOutbox task = publication.findLatestForVersion(summary.id()).orElse(null);
            return new VersionDetailView(summary.id(), summary.versionNumber(), summary.contentSha256(),
                    summary.routeCount(), summary.keyCount(), summary.sourceVersionId(),
                    summary.changeReason(), summary.createdBy(), summary.createdAt(),
                    summary.id().equals(state.desiredVersionId()),
                    summary.id().equals(state.confirmedVersionId()),
                    PublicationService.taskView(task));
        } catch (DataAccessException exception) {
            throw ApiException.infrastructure();
        }
    }
}
