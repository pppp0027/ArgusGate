package com.pppp.argusgate.center.version;

import java.time.Clock;
import java.util.List;
import java.util.UUID;

import com.pppp.argusgate.center.api.ApiException;
import com.pppp.argusgate.center.api.CenterJson;
import com.pppp.argusgate.center.api.IdempotencyService;
import com.pppp.argusgate.center.api.RequestRules;
import com.pppp.argusgate.center.api.StoredResponse;
import com.pppp.argusgate.center.api.Views.ValidationView;
import com.pppp.argusgate.center.api.Views.VersionView;
import com.pppp.argusgate.center.audit.AuditEvent;
import com.pppp.argusgate.center.audit.AuditService;
import com.pppp.argusgate.center.config.CenterProperties;
import com.pppp.argusgate.model.config.GatewayConfigDocument;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class VersionService {

    private final ConfigVersionRepository versions;
    private final ConfigurationValidationService validation;
    private final IdempotencyService idempotency;
    private final AuditService audit;
    private final CenterProperties properties;
    private final CenterJson json;
    private final TransactionTemplate transactions;
    private final Clock clock;

    public VersionService(ConfigVersionRepository versions, ConfigurationValidationService validation,
                          IdempotencyService idempotency, AuditService audit, CenterProperties properties,
                          CenterJson json, TransactionTemplate transactions, Clock clock) {
        this.versions = versions;
        this.validation = validation;
        this.idempotency = idempotency;
        this.audit = audit;
        this.properties = properties;
        this.json = json;
        this.transactions = transactions;
        this.clock = clock;
    }

    public StoredResponse createDraft(String configurationJson, String changeReason, String requestId,
                                      String idempotencyKey, String requestHash) {
        String reason = RequestRules.changeReason(changeReason);
        GatewayConfigDocument document;
        try {
            document = validation.validate(configurationJson);
        } catch (ApiException exception) {
            audit.recordRejected(properties.getActor(), AuditEvent.CREATE_DRAFT, null, null,
                    requestId, exception.field() == null ? exception.code() : exception.field());
            throw exception;
        }
        try {
            return transactions.execute(status -> {
                StoredResponse existing = idempotency.resumeOrReserve(properties.getActor(),
                        IdempotencyService.CREATE_DRAFT, idempotencyKey, requestHash);
                if (existing != null) {
                    return existing;
                }
                ConfigVersion version = newVersion(document, null, reason);
                versions.insert(version);
                audit.record(properties.getActor(), AuditEvent.CREATE_DRAFT, version.id(), null,
                        AuditEvent.SUCCEEDED, requestId, null);
                StoredResponse response = new StoredResponse(201,
                        json.write(versionView(version)));
                idempotency.complete(properties.getActor(), IdempotencyService.CREATE_DRAFT,
                        idempotencyKey, response.status(), response.body());
                return response;
            });
        } catch (IdempotencyService.IdempotentRetry retry) {
            return idempotency.recall(properties.getActor(), IdempotencyService.CREATE_DRAFT,
                    idempotencyKey, requestHash);
        } catch (ApiException exception) {
            audit.recordRejected(properties.getActor(), AuditEvent.CREATE_DRAFT, null, null,
                    requestId, exception.code());
            throw exception;
        } catch (DataAccessException exception) {
            throw ApiException.infrastructure();
        }
    }

    public StoredResponse validateVersion(UUID versionId, String requestId) {
        ConfigVersion version;
        try {
            version = versions.findById(versionId)
                    .orElseThrow(() -> ApiException.notFound("VERSION_NOT_FOUND"));
        } catch (DataAccessException exception) {
            throw ApiException.infrastructure();
        }
        try {
            validation.validate(version.content());
        } catch (ApiException exception) {
            audit.recordRejected(properties.getActor(), AuditEvent.VALIDATE, versionId, null,
                    requestId, exception.field() == null ? exception.code() : exception.field());
            throw exception;
        }
        audit.record(properties.getActor(), AuditEvent.VALIDATE, versionId, null,
                AuditEvent.SUCCEEDED, requestId, null);
        return new StoredResponse(200, json.write(new ValidationView(versionId, version.versionNumber(),
                version.contentSha256(), true)));
    }

    public List<ConfigVersionSummary> page(int page, int size) {
        try {
            return versions.page(RequestRules.page(page) * RequestRules.size(size), RequestRules.size(size));
        } catch (DataAccessException exception) {
            throw ApiException.infrastructure();
        }
    }

    public long count() {
        try {
            return versions.count();
        } catch (DataAccessException exception) {
            throw ApiException.infrastructure();
        }
    }

    public ConfigVersionSummary summary(UUID versionId) {
        try {
            return versions.findSummary(versionId).orElseThrow(() -> ApiException.notFound("VERSION_NOT_FOUND"));
        } catch (DataAccessException exception) {
            throw ApiException.infrastructure();
        }
    }

    public ConfigVersion requireVersion(UUID versionId) {
        try {
            return versions.findById(versionId).orElseThrow(() -> ApiException.notFound("VERSION_NOT_FOUND"));
        } catch (DataAccessException exception) {
            throw ApiException.infrastructure();
        }
    }

    public ConfigVersion newVersion(GatewayConfigDocument document, UUID sourceVersionId, String reason) {
        return newVersion(document, sourceVersionId, reason, properties.getActor());
    }

    public ConfigVersion newVersion(GatewayConfigDocument document, UUID sourceVersionId, String reason,
                                    String actor) {
        long number = versions.allocateVersionNumber();
        return new ConfigVersion(UUID.randomUUID(), number, document.content(), document.contentSha256(),
                document.contentMd5(), document.routeCount(), document.keyCount(), sourceVersionId,
                reason, actor, clock.instant());
    }

    public static VersionView versionView(ConfigVersion version) {
        return new VersionView(version.id(), version.versionNumber(), version.contentSha256(),
                version.routeCount(), version.keyCount(), version.sourceVersionId(), version.createdAt());
    }

    public static VersionView versionView(ConfigVersionSummary version) {
        return new VersionView(version.id(), version.versionNumber(), version.contentSha256(),
                version.routeCount(), version.keyCount(), version.sourceVersionId(), version.createdAt());
    }
}
