package com.pppp.argusgate.center.audit;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.pppp.argusgate.center.api.ApiException;
import com.pppp.argusgate.center.api.RequestRules;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AuditService {

    private final AuditRepository repository;
    private final Clock clock;

    public AuditService(AuditRepository repository, Clock clock) {
        this.repository = repository;
        this.clock = clock;
    }

    /** Appends inside the caller's transaction so successful changes and audit commit together. */
    public void record(String actor, String action, UUID versionId, UUID sourceVersionId,
                       String result, String requestId, String detailCode) {
        repository.append(UUID.randomUUID(), clock.instant(), actor, action, versionId, sourceVersionId,
                result, requestId, detailCode);
    }

    /** Records a rejected request after its business transaction rolled back. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordRejected(String actor, String action, UUID versionId, UUID sourceVersionId,
                               String requestId, String detailCode) {
        record(actor, action, versionId, sourceVersionId, AuditEvent.REJECTED, requestId, detailCode);
    }

    public List<AuditEvent> page(int page, int size) {
        try {
            return repository.page(RequestRules.page(page) * RequestRules.size(size), RequestRules.size(size));
        } catch (DataAccessException exception) {
            throw ApiException.infrastructure();
        }
    }

    public long count() {
        try {
            return repository.count();
        } catch (DataAccessException exception) {
            throw ApiException.infrastructure();
        }
    }
}
