package com.pppp.argusgate.center.audit;

import java.time.Clock;
import java.util.List;
import java.util.UUID;

import com.pppp.argusgate.center.api.ApiException;
import com.pppp.argusgate.center.api.RequestRules;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class AuditService {

    private static final Logger LOG = LoggerFactory.getLogger(AuditService.class);

    private final AuditRepository repository;
    private final Clock clock;
    private final TransactionTemplate rejectedTransactions;

    public AuditService(AuditRepository repository, Clock clock, PlatformTransactionManager transactionManager) {
        this.repository = repository;
        this.clock = clock;
        this.rejectedTransactions = new TransactionTemplate(transactionManager);
        this.rejectedTransactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** Appends inside the caller's transaction so successful changes and audit commit together. */
    public void record(String actor, String action, UUID versionId, UUID sourceVersionId,
                       String result, String requestId, String detailCode) {
        repository.append(UUID.randomUUID(), clock.instant(), actor, action, versionId, sourceVersionId,
                result, requestId, detailCode);
    }

    /** Best-effort independent audit; transaction begin/commit failures must not replace the rejection. */
    public void recordRejected(String actor, String action, UUID versionId, UUID sourceVersionId,
                               String requestId, String detailCode) {
        try {
            rejectedTransactions.executeWithoutResult(status -> record(actor, action, versionId,
                    sourceVersionId, AuditEvent.REJECTED, requestId, detailCode));
        } catch (RuntimeException exception) {
            LOG.warn("Rejected audit unavailable: action={} requestId={} exceptionType={}",
                    action, requestId, exception.getClass().getSimpleName());
        }
    }

    public List<AuditEvent> page(int page, int size) {
        try {
            return repository.page(RequestRules.offset(page, size), size);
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
