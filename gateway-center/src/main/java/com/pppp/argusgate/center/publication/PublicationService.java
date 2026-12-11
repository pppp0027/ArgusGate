package com.pppp.argusgate.center.publication;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

import com.pppp.argusgate.center.api.ApiException;
import com.pppp.argusgate.center.api.CenterJson;
import com.pppp.argusgate.center.api.IdempotencyService;
import com.pppp.argusgate.center.api.RequestRules;
import com.pppp.argusgate.center.api.StoredResponse;
import com.pppp.argusgate.center.api.Views.PublishAcceptedView;
import com.pppp.argusgate.center.api.Views.TaskView;
import com.pppp.argusgate.center.audit.AuditEvent;
import com.pppp.argusgate.center.audit.AuditService;
import com.pppp.argusgate.center.config.CenterProperties;
import com.pppp.argusgate.center.version.ConfigVersion;
import com.pppp.argusgate.center.version.ConfigVersionRepository;
import com.pppp.argusgate.center.version.ConfigVersionSummary;
import com.pppp.argusgate.center.version.ConfigurationValidationService;
import com.pppp.argusgate.center.version.VersionService;
import com.pppp.argusgate.model.config.GatewayConfigDocument;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class PublicationService {

    private final ConfigVersionRepository versions;
    private final PublicationRepository publication;
    private final VersionService versionService;
    private final ConfigurationValidationService validation;
    private final RemoteConfigPort remote;
    private final IdempotencyService idempotency;
    private final AuditService audit;
    private final CenterProperties properties;
    private final CenterJson json;
    private final TransactionTemplate transactions;
    private final Clock clock;

    public PublicationService(ConfigVersionRepository versions, PublicationRepository publication,
                              VersionService versionService, ConfigurationValidationService validation,
                              RemoteConfigPort remote, IdempotencyService idempotency, AuditService audit,
                              CenterProperties properties, CenterJson json,
                              TransactionTemplate transactions, Clock clock) {
        this.versions = versions;
        this.publication = publication;
        this.versionService = versionService;
        this.validation = validation;
        this.remote = remote;
        this.idempotency = idempotency;
        this.audit = audit;
        this.properties = properties;
        this.json = json;
        this.transactions = transactions;
        this.clock = clock;
    }

    public StoredResponse publish(UUID versionId, long expectedRevision, String changeReason,
                                  String requestId, String idempotencyKey, String requestHash) {
        String reason;
        ConfigVersion version;
        try {
            reason = RequestRules.changeReason(changeReason);
            version = versionService.requireVersion(versionId);
        } catch (ApiException exception) {
            audit.recordRejected(properties.getActor(), AuditEvent.PUBLISH_REQUESTED, versionId, null,
                    requestId, exception.code());
            throw exception;
        }
        validateForRequest(version, AuditEvent.PUBLISH_REQUESTED, requestId);
        try {
            return transactions.execute(status -> {
                StoredResponse existing = idempotency.resumeOrReserve(properties.getActor(),
                        IdempotencyService.PUBLISH, idempotencyKey, requestHash);
                if (existing != null) {
                    return existing;
                }
                PublicationState state = publication.lockState();
                requireRevision(state, expectedRevision);
                StoredResponse response = accept(version, state, AuditEvent.PUBLISH_REQUESTED,
                        requestId, true);
                idempotency.complete(properties.getActor(), IdempotencyService.PUBLISH,
                        idempotencyKey, response.status(), response.body());
                return response;
            });
        } catch (IdempotencyService.IdempotentRetry retry) {
            return idempotency.recall(properties.getActor(), IdempotencyService.PUBLISH,
                    idempotencyKey, requestHash);
        } catch (ApiException exception) {
            audit.recordRejected(properties.getActor(), AuditEvent.PUBLISH_REQUESTED, versionId, null,
                    requestId, exception.code());
            throw exception;
        } catch (DataAccessException exception) {
            throw ApiException.infrastructure();
        }
    }

    public StoredResponse rollback(UUID targetVersionId, long expectedRevision, String changeReason,
                                   String requestId, String idempotencyKey, String requestHash) {
        String reason;
        ConfigVersion target;
        try {
            reason = RequestRules.changeReason(changeReason);
            target = versionService.requireVersion(targetVersionId);
        } catch (ApiException exception) {
            audit.recordRejected(properties.getActor(), AuditEvent.ROLLBACK_REQUESTED, targetVersionId, null,
                    requestId, exception.code());
            throw exception;
        }
        validateForRequest(target, AuditEvent.ROLLBACK_REQUESTED, requestId);
        try {
            return transactions.execute(status -> {
                StoredResponse existing = idempotency.resumeOrReserve(properties.getActor(),
                        IdempotencyService.ROLLBACK, idempotencyKey, requestHash);
                if (existing != null) {
                    return existing;
                }
                PublicationState state = publication.lockState();
                requireRevision(state, expectedRevision);
                GatewayConfigDocument document = validation.validate(target.content());
                ConfigVersion rollback = versionService.newVersion(document, target.id(), reason);
                versions.insert(rollback);
                audit.record(properties.getActor(), AuditEvent.ROLLBACK_REQUESTED, rollback.id(),
                        target.id(), AuditEvent.SUCCEEDED, requestId, null);
                StoredResponse response = accept(rollback, state, AuditEvent.ROLLBACK_REQUESTED,
                        requestId, false);
                idempotency.complete(properties.getActor(), IdempotencyService.ROLLBACK,
                        idempotencyKey, response.status(), response.body());
                return response;
            });
        } catch (IdempotencyService.IdempotentRetry retry) {
            return idempotency.recall(properties.getActor(), IdempotencyService.ROLLBACK,
                    idempotencyKey, requestHash);
        } catch (ApiException exception) {
            audit.recordRejected(properties.getActor(), AuditEvent.ROLLBACK_REQUESTED, targetVersionId, null,
                    requestId, exception.code());
            throw exception;
        } catch (DataAccessException exception) {
            throw ApiException.infrastructure();
        }
    }

    public StoredResponse importCurrent(String changeReason, String requestId,
                                        String idempotencyKey, String requestHash) {
        String reason = RequestRules.changeReason(changeReason);
        StoredResponse replay;
        try {
            replay = idempotency.lookupCompleted(properties.getActor(), IdempotencyService.IMPORT,
                    idempotencyKey, requestHash);
        } catch (ApiException exception) {
            audit.recordRejected(properties.getActor(), AuditEvent.IMPORT_CURRENT, null, null,
                    requestId, exception.code());
            throw exception;
        } catch (DataAccessException exception) {
            throw ApiException.infrastructure();
        }
        if (replay != null) {
            return replay;
        }
        RemoteConfig remoteConfig;
        try {
            remoteConfig = remote.read();
        } catch (RemoteConfigException exception) {
            audit.recordRejected(properties.getActor(), AuditEvent.IMPORT_CURRENT, null, null,
                    requestId, "REMOTE_UNAVAILABLE");
            throw ApiException.infrastructure();
        }
        GatewayConfigDocument document;
        try {
            if (remoteConfig.emptyContent()) {
                throw ApiException.conflict("NO_REMOTE_CONFIGURATION", "remote configuration is absent");
            }
            document = validation.validate(remoteConfig.content());
        } catch (ApiException exception) {
            audit.recordRejected(properties.getActor(), AuditEvent.IMPORT_CURRENT, null, null,
                    requestId, exception.field() == null ? exception.code() : exception.field());
            throw exception;
        }
        try {
            return transactions.execute(status -> {
                StoredResponse existing = idempotency.resumeOrReserve(properties.getActor(),
                        IdempotencyService.IMPORT, idempotencyKey, requestHash);
                if (existing != null) {
                    return existing;
                }
                PublicationState state = publication.lockState();
                if (state.desiredVersionId() != null) {
                    throw ApiException.conflict("ALREADY_MANAGED",
                            "publication state is already managed by a desired version");
                }
                ConfigVersion baseline = versionService.newVersion(document, null, reason);
                versions.insert(baseline);
                Instant now = clock.instant();
                publication.updateState(new PublicationState(baseline.id(), null, baseline.id(),
                        remoteConfig.md5(), null, state.stateRevision() + 1,
                        properties.getActor(), now));
                audit.record(properties.getActor(), AuditEvent.IMPORT_CURRENT, baseline.id(), null,
                        AuditEvent.SUCCEEDED, requestId, null);
                StoredResponse response = new StoredResponse(201, json.write(
                        VersionService.versionView(baseline)));
                idempotency.complete(properties.getActor(), IdempotencyService.IMPORT,
                        idempotencyKey, response.status(), response.body());
                return response;
            });
        } catch (IdempotencyService.IdempotentRetry retry) {
            return idempotency.recall(properties.getActor(), IdempotencyService.IMPORT,
                    idempotencyKey, requestHash);
        } catch (ApiException exception) {
            audit.recordRejected(properties.getActor(), AuditEvent.IMPORT_CURRENT, null, null,
                    requestId, exception.code());
            throw exception;
        } catch (DataAccessException exception) {
            throw ApiException.infrastructure();
        }
    }

    private void validateForRequest(ConfigVersion version, String action, String requestId) {
        try {
            validation.validate(version.content());
        } catch (ApiException exception) {
            audit.recordRejected(properties.getActor(), action, version.id(), null, requestId,
                    exception.field() == null ? exception.code() : exception.field());
            throw exception;
        }
    }

    private void requireRevision(PublicationState state, long expectedRevision) {
        if (state.stateRevision() != expectedRevision) {
            throw ApiException.conflict("REVISION_CONFLICT", "expected revision does not match current state");
        }
    }

    private StoredResponse accept(ConfigVersion version, PublicationState state,
                                  String action, String requestId, boolean allowUnchanged) {
        Instant now = clock.instant();
        ConfigVersionSummary confirmed = state.confirmedVersionId() == null ? null
                : versions.findSummary(state.confirmedVersionId()).orElse(null);
        PublishOutbox latest = publication.findLatestForVersion(version.id()).orElse(null);
        boolean latestSettled = latest == null || latest.status() == PublishOutbox.Status.PUBLISHED
                || latest.status() == PublishOutbox.Status.SUPERSEDED;
        boolean unchanged = allowUnchanged && confirmed != null
                && confirmed.contentSha256().equals(version.contentSha256())
                && publication.countUnresolved() == 0
                && latestSettled;
        if (unchanged) {
            audit.record(properties.getActor(), action, version.id(), null, AuditEvent.SUCCEEDED,
                    requestId, "UNCHANGED");
            return new StoredResponse(202, json.write(new PublishAcceptedView(version.id(),
                    version.versionNumber(), state.stateRevision(), null, true)));
        }

        long revision = state.stateRevision() + 1;
        PublishOutbox task = new PublishOutbox(UUID.randomUUID(), version.id(), revision,
                state.confirmedVersionId(), null, null, false, PublishOutbox.Status.PENDING,
                0, now, null, null, null, null, now, now, null);
        UUID active = state.activeOutboxId();
        if (active != null) {
            PublishOutbox activeTask = publication.lockOutbox(active).orElse(null);
            if (activeTask == null) {
                active = task.id();
            } else if (activeTask.status().terminal()) {
                if (activeTask.recoveryRequired()) {
                    publication.updateOutbox(activeTask.withRecoveryRound(now));
                } else {
                    active = task.id();
                }
            }
        } else {
            active = task.id();
        }
        publication.insertOutbox(task);
        for (PublishOutbox pending : publication.lockPendingExcept(task.id())) {
            if (pending.recoveryRequired() || pending.id().equals(active)) {
                continue;
            }
            publication.updateOutbox(pending.withStatus(PublishOutbox.Status.SUPERSEDED,
                    "SUPERSEDED", now, now));
            audit.record(properties.getActor(), AuditEvent.PUBLISH_SUPERSEDED, pending.versionId(), null,
                    AuditEvent.SUCCEEDED, requestId, "SUPERSEDED");
        }
        publication.updateState(new PublicationState(version.id(), task.id(),
                state.confirmedVersionId(), state.confirmedNacosMd5(), active, revision,
                properties.getActor(), now));
        audit.record(properties.getActor(), action, version.id(), null, AuditEvent.SUCCEEDED,
                requestId, null);
        return new StoredResponse(202, json.write(new PublishAcceptedView(version.id(),
                version.versionNumber(), revision, taskView(task), false)));
    }

    public static TaskView taskView(PublishOutbox task) {
        return task == null ? null : new TaskView(task.id(), task.stateRevision(), task.status().name(),
                task.attemptCount(), task.lastErrorCode());
    }
}
