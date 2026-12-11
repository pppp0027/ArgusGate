package com.pppp.argusgate.center.publication;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import com.pppp.argusgate.center.audit.AuditEvent;
import com.pppp.argusgate.center.audit.AuditService;
import com.pppp.argusgate.center.config.CenterProperties;
import com.pppp.argusgate.center.version.ConfigVersion;
import com.pppp.argusgate.center.version.ConfigVersionRepository;
import com.pppp.argusgate.center.version.ConfigVersionSummary;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Runs the ordered publication protocol: one execution position per Nacos target, a fresh lease
 * token per claim, a persisted write intent before every external write, and a server read-back
 * before any task is confirmed. External calls never run inside a database transaction.
 */
@Component
public class PublicationWorker {

    private static final Logger LOG = LoggerFactory.getLogger(PublicationWorker.class);

    private final PublicationRepository publication;
    private final ConfigVersionRepository versions;
    private final RemoteContentClassifier classifier;
    private final RemoteConfigPort remote;
    private final AuditService audit;
    private final CenterProperties properties;
    private final TransactionTemplate transactions;
    private final java.time.Clock clock;
    private final String workerId = "center-" + UUID.randomUUID();
    private volatile boolean running = true;

    public PublicationWorker(PublicationRepository publication, ConfigVersionRepository versions,
                             RemoteContentClassifier classifier, RemoteConfigPort remote, AuditService audit,
                             CenterProperties properties, TransactionTemplate transactions,
                             java.time.Clock clock) {
        this.publication = publication;
        this.versions = versions;
        this.classifier = classifier;
        this.remote = remote;
        this.audit = audit;
        this.properties = properties;
        this.transactions = transactions;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${argusgate.center.publish.poll-interval:1s}")
    public void poll() {
        if (!running) {
            return;
        }
        try {
            runOnce();
        } catch (RuntimeException exception) {
            LOG.warn("Publication worker tick failed: {}", exception.getClass().getSimpleName());
        }
    }

    /** Claims and attempts at most one task. Visible for deterministic tests. */
    public void runOnce() {
        PublishOutbox task = transactions.execute(status -> claim());
        if (task != null) {
            attempt(task);
        }
    }

    @PreDestroy
    void stop() {
        running = false;
    }

    private PublishOutbox claim() {
        Instant now = clock.instant();
        PublicationState state = publication.lockState();
        PublishOutbox candidate = null;
        UUID activeId = state.activeOutboxId();
        if (activeId != null) {
            PublishOutbox active = publication.lockOutbox(activeId).orElse(null);
            if (active == null) {
                publication.updateState(state.withActive(null));
            } else if (!active.status().terminal()) {
                if (active.leaseActive(now) || active.nextAttemptAt().isAfter(now)) {
                    return null;
                }
                candidate = active;
            } else if (active.recoveryRequired()) {
                // An unresolved write keeps the execution position until an explicit recovery round.
                return null;
            } else {
                publication.updateState(state.withActive(null));
            }
        }
        if (candidate == null) {
            candidate = publication.lockOldestDue(now).orElse(null);
            if (candidate == null || candidate.leaseActive(now)) {
                return null;
            }
            publication.updateState(state.withActive(candidate.id()));
        }
        PublishOutbox leased = candidate.withLease(workerId,
                now.plus(properties.getPublish().getLeaseDuration()), UUID.randomUUID(),
                candidate.attemptCount() + 1, now);
        publication.updateOutbox(leased);
        return leased;
    }

    private void attempt(PublishOutbox task) {
        ConfigVersion target;
        try {
            target = versions.findById(task.versionId()).orElse(null);
        } catch (DataAccessException exception) {
            return;
        }
        if (target == null) {
            fail(task, "VERSION_MISSING");
            return;
        }
        if (task.attemptCount() > properties.getPublish().getMaxAttempts()) {
            fail(task, "ATTEMPTS_EXHAUSTED");
            return;
        }
        RemoteConfig remoteConfig;
        try {
            remoteConfig = remote.read();
        } catch (RemoteConfigException exception) {
            retryOrFail(task, "REMOTE_READ_FAILED", exception.retryable());
            return;
        }
        RemoteContentClassifier.Result result = classify(remoteConfig, target);
        if (result == null) {
            return;
        }
        switch (result.kind()) {
            case TARGET -> complete(task, remoteConfig.md5(), "ALREADY_PRESENT");
            case FIRST_CREATE -> {
                if (isDesired(task)) {
                    write(task, target, null, true);
                } else {
                    supersede(task);
                }
            }
            case BASELINE -> {
                if (isDesired(task)) {
                    write(task, target, remoteConfig.md5(), false);
                } else {
                    supersede(task);
                }
            }
            case CONFLICT -> conflict(task, result.conflictCode());
        }
    }

    private RemoteContentClassifier.Result classify(RemoteConfig remoteConfig, ConfigVersion target) {
        try {
            PublicationState state = publication.readState();
            ConfigVersionSummary confirmed = state.confirmedVersionId() == null ? null
                    : versions.findSummary(state.confirmedVersionId()).orElse(null);
            return classifier.classify(remoteConfig, target, confirmed);
        } catch (DataAccessException exception) {
            return null;
        }
    }

    private boolean isDesired(PublishOutbox task) {
        try {
            return matchesDesired(task, publication.readState());
        } catch (DataAccessException exception) {
            return false;
        }
    }

    private static boolean matchesDesired(PublishOutbox task, PublicationState state) {
        return task.id().equals(state.desiredOutboxId())
                && task.stateRevision() == state.stateRevision()
                && task.versionId().equals(state.desiredVersionId());
    }

    private void write(PublishOutbox task, ConfigVersion target, String casBaseMd5, boolean create) {
        Boolean authorized;
        try {
            authorized = transactions.execute(status -> authorizeWrite(task, casBaseMd5));
        } catch (DataAccessException exception) {
            return;
        }
        if (authorized == null || !authorized) {
            return;
        }
        String failureCode = null;
        try {
            if (create) {
                remote.create(target.content());
            } else if (!remote.cas(target.content(), casBaseMd5)) {
                failureCode = "REMOTE_CAS_REJECTED";
            }
        } catch (RemoteConfigException exception) {
            failureCode = exception.retryable() ? "REMOTE_WRITE_FAILED" : "REMOTE_WRITE_REJECTED";
        }
        verifyAfterWrite(task, target, failureCode);
    }

    private boolean authorizeWrite(PublishOutbox lease, String casBaseMd5) {
        Instant now = clock.instant();
        PublicationState state = publication.lockState();
        PublishOutbox current = publication.lockOutbox(lease.id()).orElse(null);
        if (stale(current, lease) || !lease.id().equals(state.activeOutboxId())) {
            return false;
        }
        if (!matchesDesired(current, state)) {
            if (publication.updateOutboxFenced(current.withStatus(PublishOutbox.Status.SUPERSEDED,
                    "SUPERSEDED", now, now).withRecoveryRequired(false), lease.leaseToken())) {
                audit.record(properties.getActor(), AuditEvent.PUBLISH_SUPERSEDED, current.versionId(),
                        null, AuditEvent.SUCCEEDED, requestId(lease), "SUPERSEDED");
            }
            return false;
        }
        PublishOutbox intent = new PublishOutbox(current.id(), current.versionId(),
                current.stateRevision(), state.confirmedVersionId(), casBaseMd5, now, true,
                PublishOutbox.Status.PUBLISHING, current.attemptCount(), current.nextAttemptAt(),
                current.leaseOwner(), current.leaseUntil(), current.leaseToken(),
                current.lastErrorCode(), current.createdAt(), now, null);
        return publication.updateOutboxFenced(intent, lease.leaseToken());
    }

    private void verifyAfterWrite(PublishOutbox task, ConfigVersion target, String failureCode) {
        boolean retryable = failureCode == null || "REMOTE_WRITE_FAILED".equals(failureCode)
                || "REMOTE_CAS_REJECTED".equals(failureCode);
        RemoteConfig after;
        try {
            after = remote.read();
        } catch (RemoteConfigException exception) {
            retryOrFail(task, failureCode == null ? "REMOTE_READ_FAILED" : failureCode, true);
            return;
        }
        RemoteContentClassifier.Result result = classify(after, target);
        if (result == null) {
            return;
        }
        switch (result.kind()) {
            case TARGET -> complete(task, after.md5(),
                    failureCode == null ? null : "RECOVERED_AFTER_" + failureCode);
            case BASELINE, FIRST_CREATE -> {
                if (isDesired(task)) {
                    if (retryable) {
                        retryOrFail(task, failureCode == null ? "REMOTE_WRITE_NOT_APPLIED"
                                : failureCode, true);
                    } else {
                        failResolved(task, failureCode == null ? "REMOTE_WRITE_REJECTED"
                                : failureCode);
                    }
                } else {
                    supersede(task);
                }
            }
            case CONFLICT -> conflict(task, result.conflictCode());
        }
    }

    private void retryOrFail(PublishOutbox task, String code, boolean retryable) {
        if (!retryable || task.attemptCount() >= properties.getPublish().getMaxAttempts()) {
            fail(task, code);
        } else {
            scheduleRetry(task, code);
        }
    }

    private void scheduleRetry(PublishOutbox task, String code) {
        Duration delay = backoff(task.attemptCount());
        try {
            transactions.executeWithoutResult(status -> {
                Instant now = clock.instant();
                PublishOutbox current = publication.lockOutbox(task.id()).orElse(null);
                if (stale(current, task)) {
                    return;
                }
                publication.updateOutboxFenced(current.withStatus(PublishOutbox.Status.PENDING, code,
                        now.plus(delay), now), task.leaseToken());
            });
        } catch (DataAccessException exception) {
            LOG.warn("Publication retry persistence failed for task {}", task.id());
        }
    }

    private void fail(PublishOutbox task, String code) {
        try {
            transactions.executeWithoutResult(status -> {
                Instant now = clock.instant();
                PublicationState state = publication.lockState();
                PublishOutbox current = publication.lockOutbox(task.id()).orElse(null);
                if (stale(current, task)) {
                    return;
                }
                boolean unresolved = current.recoveryRequired();
                if (!publication.updateOutboxFenced(current.withStatus(PublishOutbox.Status.FAILED, code,
                        now, now), task.leaseToken())) {
                    return;
                }
                if (!unresolved && task.id().equals(state.activeOutboxId())) {
                    publication.updateState(state.withActive(null));
                }
                audit.record(properties.getActor(), AuditEvent.PUBLISH_FAILED, current.versionId(), null,
                        AuditEvent.FAILED, requestId(task), code);
            });
        } catch (DataAccessException exception) {
            LOG.warn("Publication failure persistence failed for task {}", task.id());
        }
    }

    /** Fails a task whose remote outcome was observed as not applied; no recovery is needed. */
    private void failResolved(PublishOutbox task, String code) {
        try {
            transactions.executeWithoutResult(status -> {
                Instant now = clock.instant();
                PublicationState state = publication.lockState();
                PublishOutbox current = publication.lockOutbox(task.id()).orElse(null);
                if (stale(current, task)) {
                    return;
                }
                if (!publication.updateOutboxFenced(current.withStatus(PublishOutbox.Status.FAILED, code,
                        now, now).withRecoveryRequired(false), task.leaseToken())) {
                    return;
                }
                if (task.id().equals(state.activeOutboxId())) {
                    publication.updateState(state.withActive(null));
                }
                audit.record(properties.getActor(), AuditEvent.PUBLISH_FAILED, current.versionId(), null,
                        AuditEvent.FAILED, requestId(task), code);
            });
        } catch (DataAccessException exception) {
            LOG.warn("Publication failure persistence failed for task {}", task.id());
        }
    }

    private void conflict(PublishOutbox task, String code) {
        try {
            transactions.executeWithoutResult(status -> {
                Instant now = clock.instant();
                PublicationState state = publication.lockState();
                PublishOutbox current = publication.lockOutbox(task.id()).orElse(null);
                if (stale(current, task)) {
                    return;
                }
                if (!publication.updateOutboxFenced(current.withStatus(PublishOutbox.Status.CONFLICT,
                        code, now, now).withRecoveryRequired(false), task.leaseToken())) {
                    return;
                }
                if (task.id().equals(state.activeOutboxId())) {
                    publication.updateState(state.withActive(null));
                }
                audit.record(properties.getActor(), AuditEvent.PUBLISH_FAILED, current.versionId(), null,
                        AuditEvent.CONFLICT, requestId(task), code);
            });
        } catch (DataAccessException exception) {
            LOG.warn("Publication conflict persistence failed for task {}", task.id());
        }
    }

    private void supersede(PublishOutbox task) {
        try {
            transactions.executeWithoutResult(status -> {
                Instant now = clock.instant();
                PublicationState state = publication.lockState();
                PublishOutbox current = publication.lockOutbox(task.id()).orElse(null);
                if (stale(current, task)) {
                    return;
                }
                if (!publication.updateOutboxFenced(current.withStatus(PublishOutbox.Status.SUPERSEDED,
                        "SUPERSEDED", now, now).withRecoveryRequired(false), task.leaseToken())) {
                    return;
                }
                if (task.id().equals(state.activeOutboxId())) {
                    publication.updateState(state.withActive(null));
                }
                audit.record(properties.getActor(), AuditEvent.PUBLISH_SUPERSEDED, current.versionId(),
                        null, AuditEvent.SUCCEEDED, requestId(task), "SUPERSEDED");
            });
        } catch (DataAccessException exception) {
            LOG.warn("Publication supersede persistence failed for task {}", task.id());
        }
    }

    private void complete(PublishOutbox task, String remoteMd5, String detailCode) {
        try {
            transactions.executeWithoutResult(status -> {
                Instant now = clock.instant();
                PublicationState state = publication.lockState();
                PublishOutbox current = publication.lockOutbox(task.id()).orElse(null);
                if (stale(current, task)) {
                    return;
                }
                PublishOutbox published = current.withStatus(PublishOutbox.Status.PUBLISHED, null, now, now)
                        .withRecoveryRequired(false);
                if (!publication.updateOutboxFenced(published, task.leaseToken())) {
                    return;
                }
                UUID nextActive = task.id().equals(state.activeOutboxId()) ? null : state.activeOutboxId();
                publication.updateState(state.withConfirmed(current.versionId(), remoteMd5, nextActive));
                audit.record(properties.getActor(), AuditEvent.PUBLISH_SUCCEEDED, current.versionId(), null,
                        AuditEvent.SUCCEEDED, requestId(task), detailCode);
            });
        } catch (DataAccessException exception) {
            LOG.warn("Publication confirmation persistence failed for task {}", task.id());
        }
    }

    private static boolean stale(PublishOutbox current, PublishOutbox lease) {
        return current == null || current.status().terminal() || lease.leaseToken() == null
                || !lease.leaseToken().equals(current.leaseToken())
                || current.stateRevision() != lease.stateRevision();
    }

    private Duration backoff(int attempts) {
        long max = properties.getPublish().getMaxBackoff().toMillis();
        long delay = properties.getPublish().getInitialBackoff().toMillis();
        for (int index = 1; index < attempts && delay < max; index++) {
            delay = Math.min(delay * 2, max);
        }
        long jitter = delay / 5;
        long jittered = delay - jitter + ThreadLocalRandom.current().nextLong(jitter * 2 + 1);
        return Duration.ofMillis(Math.max(1, Math.min(jittered, max)));
    }

    private static String requestId(PublishOutbox task) {
        return "publication-" + task.id();
    }
}
