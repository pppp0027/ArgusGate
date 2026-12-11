package com.pppp.argusgate.center.publication;

import java.time.Instant;
import java.util.UUID;

/** The single-row desired and confirmed state owned by the configuration center. */
public record PublicationState(UUID desiredVersionId, UUID desiredOutboxId, UUID confirmedVersionId,
                               String confirmedNacosMd5, UUID activeOutboxId, long stateRevision,
                               String updatedBy, Instant updatedAt) {

    public PublicationState {
        if (stateRevision < 0 || updatedBy == null || updatedAt == null) {
            throw new IllegalArgumentException("publication state is incomplete");
        }
        if ((confirmedVersionId == null) != (confirmedNacosMd5 == null)) {
            throw new IllegalArgumentException("confirmed version and remote MD5 must be present together");
        }
    }

    public PublicationState withActive(UUID nextActiveOutboxId) {
        return new PublicationState(desiredVersionId, desiredOutboxId, confirmedVersionId,
                confirmedNacosMd5, nextActiveOutboxId, stateRevision, updatedBy, updatedAt);
    }

    /** Records a worker-confirmed remote baseline without touching desired state or revision. */
    public PublicationState withConfirmed(UUID nextConfirmedVersionId, String nextConfirmedNacosMd5,
                                          UUID nextActiveOutboxId) {
        return new PublicationState(desiredVersionId, desiredOutboxId, nextConfirmedVersionId,
                nextConfirmedNacosMd5, nextActiveOutboxId, stateRevision, updatedBy, updatedAt);
    }

    @Override
    public String toString() {
        return "PublicationState[desired=" + desiredVersionId + ", confirmed=" + confirmedVersionId
                + ", revision=" + stateRevision + ", active=" + activeOutboxId + "]";
    }
}
