package com.pppp.argusgate.center;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pppp.argusgate.center.api.ApiException;
import com.pppp.argusgate.center.api.StoredResponse;
import com.pppp.argusgate.center.api.Views.PublicationView;
import com.pppp.argusgate.center.audit.AuditEvent;
import com.pppp.argusgate.center.audit.AuditRepository;
import com.pppp.argusgate.center.publication.PublicationRepository;
import com.pppp.argusgate.center.publication.PublicationService;
import com.pppp.argusgate.center.publication.PublicationStatusService;
import com.pppp.argusgate.center.publication.PublicationWorker;
import com.pppp.argusgate.center.publication.PublishOutbox;
import com.pppp.argusgate.center.publication.RemoteConfig;
import com.pppp.argusgate.center.testing.CenterTestConfiguration;
import com.pppp.argusgate.center.testing.FakeRemoteConfig;
import com.pppp.argusgate.center.testing.MutableClock;
import com.pppp.argusgate.center.version.ConfigVersionRepository;
import com.pppp.argusgate.center.version.VersionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doAnswer;

@SpringBootTest
@Import(CenterTestConfiguration.class)
class PublicationWorkerIntegrationTest {

    static final String VALID_CONFIG = """
            {"schemaVersion":1,"routes":[{"route-id":"demo","path-pattern":"/demo/**",
             "methods":["GET"],"auth-policy":"NONE","upstream-uri":"http://127.0.0.1:9000"}],
             "api-keys":[]}
            """;
    static final String SECOND_CONFIG = """
            {"schemaVersion":1,"routes":[{"route-id":"demo","path-pattern":"/demo/**",
             "methods":["GET"],"auth-policy":"NONE","upstream-uri":"http://127.0.0.1:9001"}],
             "api-keys":[]}
            """;
    static final String UNKNOWN_CONFIG = """
            {"schemaVersion":1,"routes":[{"route-id":"demo","path-pattern":"/demo/**",
             "methods":["GET"],"auth-policy":"NONE","upstream-uri":"http://127.0.0.1:9999"}],
             "api-keys":[]}
            """;

    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private ObjectMapper mapper;
    @Autowired
    private FakeRemoteConfig remote;
    @Autowired
    private MutableClock clock;
    @Autowired
    private PublicationWorker worker;
    @Autowired
    private PublicationService publications;
    @MockitoSpyBean
    private PublicationRepository publicationRepository;
    @Autowired
    private PublicationStatusService status;
    @Autowired
    private VersionService versionService;
    @Autowired
    private ConfigVersionRepository versions;
    @Autowired
    private AuditRepository audits;

    @BeforeEach
    void reset() {
        jdbc.update("DELETE FROM idempotency_record");
        jdbc.update("DELETE FROM audit_event");
        jdbc.update("DELETE FROM publish_outbox");
        jdbc.update("DELETE FROM config_version");
        jdbc.update("UPDATE version_sequence SET next_version_number = 1");
        jdbc.update("""
                UPDATE publication_state SET desired_version_id = NULL, desired_outbox_id = NULL,
                    confirmed_version_id = NULL, confirmed_nacos_md5 = NULL, active_outbox_id = NULL,
                    state_revision = 0, updated_by = 'system', updated_at = CURRENT_TIMESTAMP
                """);
        remote.reset();
        clock.set(Instant.parse("2026-01-01T00:00:00Z"));
    }

    @Test
    void firstCreateIsConfirmedByReadBack() throws Exception {
        String versionId = draft(VALID_CONFIG);
        publish(versionId, 0);

        worker.runOnce();

        PublishOutbox task = latestTask(versionId);
        assertThat(task.status()).isEqualTo(PublishOutbox.Status.PUBLISHED);
        assertThat(remote.created()).containsExactly(versions.findById(uuid(versionId)).orElseThrow().content());
        assertThat(remote.casAttempts()).isEmpty();
        var state = publicationRepository.readState();
        assertThat(state.confirmedVersionId()).hasToString(versionId);
        assertThat(state.confirmedNacosMd5())
                .isEqualTo(RemoteConfig.md5(versions.findById(uuid(versionId)).orElseThrow().content()));
        assertThat(state.activeOutboxId()).isNull();
        assertThat(audits.page(0, 20)).extracting(AuditEvent::action)
                .contains(AuditEvent.PUBLISH_SUCCEEDED);
    }

    @Test
    void importBaselineUsesRawRemoteMd5ForCas() throws Exception {
        String raw = new ObjectMapper().writerWithDefaultPrettyPrinter()
                .writeValueAsString(new ObjectMapper().readTree(VALID_CONFIG));
        remote.setContent(raw);
        publications.importCurrent("adopt", "req", null, "hash");

        String versionId = draft(SECOND_CONFIG);
        publish(versionId, 1);
        worker.runOnce();

        assertThat(remote.created()).isEmpty();
        assertThat(remote.casAttempts()).hasSize(1);
        assertThat(remote.casBaseMd5s()).containsExactly(RemoteConfig.md5(raw));
        assertThat(latestTask(versionId).status()).isEqualTo(PublishOutbox.Status.PUBLISHED);
    }

    @Test
    void driftIsNotOverwritten() throws Exception {
        remote.setContent(VALID_CONFIG);
        publications.importCurrent("adopt", "req", null, "hash");
        String baseline = publicationRepository.readState().confirmedVersionId().toString();

        String versionId = draft(SECOND_CONFIG);
        publish(versionId, 1);
        remote.setContent(UNKNOWN_CONFIG);
        worker.runOnce();

        PublishOutbox task = latestTask(versionId);
        assertThat(task.status()).isEqualTo(PublishOutbox.Status.CONFLICT);
        assertThat(task.lastErrorCode()).isEqualTo("REMOTE_DRIFT");
        assertThat(remote.writes()).isZero();
        assertThat(publicationRepository.readState().confirmedVersionId()).hasToString(baseline);
        assertThat(publicationRepository.readState().activeOutboxId()).isNull();
        assertThat(audits.page(0, 20)).extracting(AuditEvent::result).contains(AuditEvent.CONFLICT);
    }

    @Test
    void targetAlreadyPresentConfirmsWithoutWriting() throws Exception {
        remote.setContent(VALID_CONFIG);
        publications.importCurrent("adopt", "req", null, "hash");
        String versionId = draft(SECOND_CONFIG);
        remote.setContent(versions.findById(uuid(versionId)).orElseThrow().content());

        publish(versionId, 1);
        worker.runOnce();

        assertThat(latestTask(versionId).status()).isEqualTo(PublishOutbox.Status.PUBLISHED);
        assertThat(remote.casAttempts()).isEmpty();
        assertThat(remote.created()).isEmpty();
        assertThat(publicationRepository.readState().confirmedVersionId()).hasToString(versionId);
    }

    @Test
    void writeThatLandedBeforeCrashIsRecoveredFromPersistence() throws Exception {
        remote.setContent(VALID_CONFIG);
        publications.importCurrent("adopt", "req", null, "hash");
        String versionId = draft(SECOND_CONFIG);
        publish(versionId, 1);

        PublishOutbox task = latestTask(versionId);
        jdbc.update("""
                UPDATE publish_outbox SET status = 'PUBLISHING', recovery_required = TRUE,
                    lease_owner = 'dead-worker', lease_until = ?, lease_token = ?
                WHERE id = ?
                """, java.sql.Timestamp.from(Instant.parse("2025-12-31T23:59:00Z")),
                UUID.randomUUID().toString(), task.id().toString());
        remote.setContent(versions.findById(uuid(versionId)).orElseThrow().content());

        clock.advance(Duration.ofSeconds(10));
        worker.runOnce();

        assertThat(latestTask(versionId).status()).isEqualTo(PublishOutbox.Status.PUBLISHED);
        assertThat(remote.writes()).isZero();
        assertThat(publicationRepository.readState().confirmedVersionId()).hasToString(versionId);
    }

    @Test
    void authorizedOldWriteIsRecoveredBeforeTheNewDesiredVersionRuns() throws Exception {
        String first = draft(VALID_CONFIG);
        publish(first, 0);
        remote.enqueueRead(null);
        remote.enqueueReadFailure(FakeRemoteConfig.retryableFailure());
        worker.runOnce();
        assertThat(latestTask(first).recoveryRequired()).isTrue();

        String second = draft(SECOND_CONFIG);
        publish(second, 1);

        PublicationView blocked = status.view();
        assertThat(blocked.blockingTask()).isNotNull();
        assertThat(blocked.blockingReason()).isEqualTo("PREDECESSOR_RESULT_UNKNOWN");
        assertThat(blocked.task().taskId()).isNotEqualTo(blocked.blockingTask().taskId());

        clock.advance(Duration.ofSeconds(5));
        worker.runOnce();
        worker.runOnce();

        assertThat(remote.created()).containsExactly(versions.findById(uuid(first)).orElseThrow().content());
        assertThat(remote.casAttempts()).containsExactly(versions.findById(uuid(second)).orElseThrow().content());
        assertThat(publicationRepository.readState().confirmedVersionId()).hasToString(second);
        assertThat(publicationRepository.countUnfinished()).isZero();
    }

    @Test
    void sameVersionRepublishSupersedesTheOldTaskBeforeWriting() throws Exception {
        String versionId = draft(VALID_CONFIG);
        UUID first = publishTask(versionId, 0);
        UUID second = publishTask(versionId, 1);

        var accepted = publicationRepository.readState();
        assertThat(accepted.activeOutboxId()).isEqualTo(first);
        assertThat(accepted.desiredOutboxId()).isEqualTo(second);
        assertThat(accepted.stateRevision()).isEqualTo(2);

        worker.runOnce();

        assertThat(task(first).status()).isEqualTo(PublishOutbox.Status.SUPERSEDED);
        assertThat(task(first).recoveryRequired()).isFalse();
        assertThat(task(second).status()).isEqualTo(PublishOutbox.Status.PENDING);
        assertThat(remote.writes()).isZero();
        assertThat(publicationRepository.readState().confirmedVersionId()).isNull();

        worker.runOnce();

        assertThat(task(second).status()).isEqualTo(PublishOutbox.Status.PUBLISHED);
        assertThat(remote.created()).containsExactly(versions.findById(uuid(versionId)).orElseThrow().content());
        assertThat(remote.casAttempts()).isEmpty();
        var completed = publicationRepository.readState();
        assertThat(completed.desiredOutboxId()).isEqualTo(second);
        assertThat(completed.confirmedVersionId()).hasToString(versionId);
        assertThat(completed.stateRevision()).isEqualTo(task(second).stateRevision());
        assertThat(completed.activeOutboxId()).isNull();
    }

    @Test
    void sameVersionRepublishBeforeAuthorizationPreventsTheOldWrite() throws Exception {
        String versionId = draft(VALID_CONFIG);
        UUID first = publishTask(versionId, 0);
        CountDownLatch beforeAuthorization = new CountDownLatch(1);
        CountDownLatch continueAuthorization = new CountDownLatch(1);
        AtomicInteger stateLocks = new AtomicInteger();
        doAnswer(invocation -> {
            // The claim is the first lock; pause authorization before it acquires any row lock.
            if (stateLocks.incrementAndGet() == 2) {
                beforeAuthorization.countDown();
                assertThat(continueAuthorization.await(20, TimeUnit.SECONDS)).isTrue();
            }
            return invocation.callRealMethod();
        }).when(publicationRepository).lockState();

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<?> attempt = executor.submit(worker::runOnce);
            assertThat(beforeAuthorization.await(20, TimeUnit.SECONDS)).isTrue();
            UUID second = publishTask(versionId, 1);
            assertThat(publicationRepository.readState().desiredOutboxId()).isEqualTo(second);
            assertThat(publicationRepository.readState().activeOutboxId()).isEqualTo(first);
            continueAuthorization.countDown();
            attempt.get(20, TimeUnit.SECONDS);

            assertThat(task(first).status()).isEqualTo(PublishOutbox.Status.SUPERSEDED);
            assertThat(task(first).recoveryRequired()).isFalse();
            assertThat(task(second).status()).isEqualTo(PublishOutbox.Status.PENDING);
            assertThat(remote.writes()).isZero();
            assertThat(publicationRepository.readState().confirmedVersionId()).isNull();

            worker.runOnce();

            assertThat(task(second).status()).isEqualTo(PublishOutbox.Status.PUBLISHED);
            assertThat(remote.created()).containsExactly(versions.findById(uuid(versionId)).orElseThrow().content());
            assertThat(remote.casAttempts()).isEmpty();
            var completed = publicationRepository.readState();
            assertThat(completed.desiredOutboxId()).isEqualTo(second);
            assertThat(completed.confirmedVersionId()).hasToString(versionId);
            assertThat(completed.stateRevision()).isEqualTo(task(second).stateRevision());
            assertThat(completed.activeOutboxId()).isNull();
        } finally {
            continueAuthorization.countDown();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(20, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void sameVersionPredecessorRecoveryDoesNotCompleteTheDesiredTask() throws Exception {
        String versionId = draft(VALID_CONFIG);
        UUID first = publishTask(versionId, 0);
        remote.enqueueRead(null);
        remote.enqueueReadFailure(FakeRemoteConfig.retryableFailure());
        worker.runOnce();
        assertThat(task(first).recoveryRequired()).isTrue();

        UUID second = publishTask(versionId, 1);
        PublicationView blocked = status.view();
        assertThat(blocked.task().taskId()).isEqualTo(second);
        assertThat(blocked.blockingTask().taskId()).isEqualTo(first);
        assertThat(blocked.blockingReason()).isEqualTo("PREDECESSOR_RESULT_UNKNOWN");

        clock.advance(Duration.ofSeconds(5));
        worker.runOnce();

        assertThat(task(first).status()).isEqualTo(PublishOutbox.Status.PUBLISHED);
        assertThat(task(first).recoveryRequired()).isFalse();
        assertThat(task(second).status()).isEqualTo(PublishOutbox.Status.PENDING);
        var recovered = publicationRepository.readState();
        assertThat(recovered.desiredOutboxId()).isEqualTo(second);
        assertThat(recovered.confirmedVersionId()).hasToString(versionId);
        assertThat(recovered.stateRevision()).isEqualTo(task(second).stateRevision());
        PublicationView pending = status.view();
        assertThat(pending.task().taskId()).isEqualTo(second);
        assertThat(pending.task().status()).isEqualTo("PENDING");
        assertThat(pending.blockingTask()).isNull();
        assertThat(remote.writes()).isEqualTo(1);

        worker.runOnce();

        assertThat(task(second).status()).isEqualTo(PublishOutbox.Status.PUBLISHED);
        assertThat(publicationRepository.readState().desiredOutboxId()).isEqualTo(second);
        assertThat(publicationRepository.readState().activeOutboxId()).isNull();
        assertThat(remote.created()).containsExactly(versions.findById(uuid(versionId)).orElseThrow().content());
        assertThat(remote.casAttempts()).isEmpty();
        assertThat(publicationRepository.countUnfinished()).isZero();
    }

    @Test
    void transientFailureRetriesAndThenSucceeds() throws Exception {
        String versionId = draft(VALID_CONFIG);
        publish(versionId, 0);
        remote.enqueueReadFailure(FakeRemoteConfig.retryableFailure());

        worker.runOnce();
        assertThat(latestTask(versionId).status()).isEqualTo(PublishOutbox.Status.PENDING);

        clock.advance(Duration.ofSeconds(5));
        worker.runOnce();

        assertThat(latestTask(versionId).status()).isEqualTo(PublishOutbox.Status.PUBLISHED);
        assertThat(remote.created()).hasSize(1);
    }

    @Test
    void exhaustedReadFailuresClearTheExecutionPosition() throws Exception {
        String versionId = draft(VALID_CONFIG);
        publish(versionId, 0);
        for (int attempt = 0; attempt < 3; attempt++) {
            remote.enqueueReadFailure(FakeRemoteConfig.retryableFailure());
            worker.runOnce();
            clock.advance(Duration.ofSeconds(5));
        }

        PublishOutbox failed = latestTask(versionId);
        assertThat(failed.status()).isEqualTo(PublishOutbox.Status.FAILED);
        assertThat(failed.recoveryRequired()).isFalse();
        assertThat(publicationRepository.readState().activeOutboxId()).isNull();
        assertThat(publicationRepository.readState().desiredVersionId()).hasToString(versionId);

        publish(versionId, 1);
        worker.runOnce();
        assertThat(publicationRepository.readState().confirmedVersionId()).hasToString(versionId);
    }

    @Test
    void unresolvedWriteKeepsExecutionPositionAndBlocksUntilExplicitRecovery() throws Exception {
        remote.setContent(VALID_CONFIG);
        publications.importCurrent("adopt", "req", null, "hash");
        String versionId = draft(SECOND_CONFIG);
        publish(versionId, 1);
        String baseline = remote.content();

        for (int attempt = 0; attempt < 3; attempt++) {
            remote.enqueueRead(baseline);
            remote.enqueueReadFailure(FakeRemoteConfig.retryableFailure());
            worker.runOnce();
            clock.advance(Duration.ofSeconds(5));
        }

        PublishOutbox unresolved = latestTask(versionId);
        assertThat(unresolved.status()).isEqualTo(PublishOutbox.Status.FAILED);
        assertThat(unresolved.recoveryRequired()).isTrue();
        assertThat(publicationRepository.readState().activeOutboxId()).isEqualTo(unresolved.id());

        publish(versionId, 2);
        PublicationView blocked = status.view();
        assertThat(blocked.blockingReason()).isEqualTo("PREDECESSOR_RESULT_UNKNOWN");
        assertThat(blocked.blockingTask().taskId()).isEqualTo(unresolved.id());

        worker.runOnce();
        worker.runOnce();
        assertThat(publicationRepository.readState().confirmedVersionId()).hasToString(versionId);
        assertThat(publicationRepository.countUnfinished()).isZero();
    }

    @Test
    void deterministicWriteRejectionFailsWithoutBlocking() throws Exception {
        remote.setContent(VALID_CONFIG);
        publications.importCurrent("adopt", "req", null, "hash");
        String versionId = draft(SECOND_CONFIG);
        publish(versionId, 1);
        remote.enqueueWriteFailure(FakeRemoteConfig.deterministicFailure());

        worker.runOnce();

        PublishOutbox failed = latestTask(versionId);
        assertThat(failed.status()).isEqualTo(PublishOutbox.Status.FAILED);
        assertThat(failed.recoveryRequired()).isFalse();
        assertThat(publicationRepository.readState().activeOutboxId()).isNull();
        assertThat(remote.writes()).isZero();
    }

    @Test
    void casRejectionFollowedByTargetReadBackConfirmsSuccess() throws Exception {
        remote.setContent(VALID_CONFIG);
        publications.importCurrent("adopt", "req", null, "hash");
        String versionId = draft(SECOND_CONFIG);
        String target = versions.findById(uuid(versionId)).orElseThrow().content();
        publish(versionId, 1);

        remote.enqueueRead(remote.content());
        remote.setContent(target);
        worker.runOnce();

        PublishOutbox task = latestTask(versionId);
        assertThat(task.status()).isEqualTo(PublishOutbox.Status.PUBLISHED);
        assertThat(remote.casAttempts()).hasSize(1);
    }

    @Test
    void staleLeaseCannotPersistResults() throws Exception {
        String versionId = draft(VALID_CONFIG);
        PublishOutbox task = new PublishOutbox(UUID.randomUUID(), uuid(versionId), 999, null, null,
                null, false, PublishOutbox.Status.PENDING, 0, clock.instant(), null, null, null, null,
                clock.instant(), clock.instant(), null);
        publicationRepository.insertOutbox(task);
        UUID token = UUID.randomUUID();
        PublishOutbox leased = task.withLease("worker-a", clock.instant().plusSeconds(30), token, 1,
                clock.instant());
        publicationRepository.updateOutbox(leased);

        PublishOutbox result = leased.withStatus(PublishOutbox.Status.PUBLISHED, null,
                clock.instant(), clock.instant());
        assertThat(publicationRepository.updateOutboxFenced(result, UUID.randomUUID())).isFalse();
        assertThat(publicationRepository.findOutbox(task.id()).orElseThrow().status())
                .isEqualTo(PublishOutbox.Status.PUBLISHING);
        assertThat(publicationRepository.updateOutboxFenced(result, token)).isTrue();
        assertThat(publicationRepository.findOutbox(task.id()).orElseThrow().status())
                .isEqualTo(PublishOutbox.Status.PUBLISHED);
    }

    @Test
    void concurrentPublishesOnTheSameRevisionAllowExactlyOne() throws Exception {
        String versionId = draft(VALID_CONFIG);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<StoredResponse> first = executor.submit(() -> {
                start.await();
                return publications.publish(uuid(versionId), 0, "one", "req-1", null, "h1");
            });
            Future<StoredResponse> second = executor.submit(() -> {
                start.await();
                return publications.publish(uuid(versionId), 0, "two", "req-2", null, "h2");
            });
            start.countDown();
            int accepted = 0;
            int conflicts = 0;
            for (Future<StoredResponse> future : List.of(first, second)) {
                try {
                    future.get(20, TimeUnit.SECONDS);
                    accepted++;
                } catch (java.util.concurrent.ExecutionException exception) {
                    assertThat(exception.getCause()).isInstanceOf(ApiException.class);
                    assertThat(((ApiException) exception.getCause()).code()).isEqualTo("REVISION_CONFLICT");
                    conflicts++;
                }
            }
            assertThat(accepted).isEqualTo(1);
            assertThat(conflicts).isEqualTo(1);
            assertThat(publicationRepository.readState().stateRevision()).isEqualTo(1);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void concurrentImportAndFirstPublishAllowExactlyOneTakeover() throws Exception {
        remote.setContent(VALID_CONFIG);
        String versionId = draft(VALID_CONFIG);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<String> importResult = executor.submit(() -> {
                start.await();
                try {
                    publications.importCurrent("adopt", "req-import", null, "h-import");
                    return "IMPORT";
                } catch (ApiException exception) {
                    return exception.code();
                }
            });
            Future<String> publishResult = executor.submit(() -> {
                start.await();
                try {
                    publications.publish(uuid(versionId), 0, "release", "req-publish", null, "h-publish");
                    return "PUBLISH";
                } catch (ApiException exception) {
                    return exception.code();
                }
            });
            start.countDown();
            List<String> results = List.of(importResult.get(20, TimeUnit.SECONDS),
                    publishResult.get(20, TimeUnit.SECONDS));
            assertThat(results).containsAnyOf("IMPORT", "PUBLISH");
            assertThat(results.stream().filter("IMPORT"::equals).count()
                    + results.stream().filter("PUBLISH"::equals).count()).isEqualTo(1);
            assertThat(results).anyMatch(result -> result.equals("ALREADY_MANAGED")
                    || result.equals("REVISION_CONFLICT"));
            assertThat(publicationRepository.readState().desiredVersionId()).isNotNull();
        } finally {
            executor.shutdownNow();
        }
    }

    private String draft(String configuration) throws Exception {
        StoredResponse stored = versionService.createDraft(configuration, "seed", "test-request",
                null, "hash");
        return mapper.readTree(stored.body()).get("versionId").asText();
    }

    private StoredResponse publish(String versionId, long revision) {
        StoredResponse stored = publications.publish(uuid(versionId), revision, "release",
                "test-request", null, "hash");
        assertThat(stored.status()).isEqualTo(202);
        return stored;
    }

    private UUID publishTask(String versionId, long revision) throws Exception {
        StoredResponse stored = publish(versionId, revision);
        return uuid(mapper.readTree(stored.body()).get("task").get("taskId").asText());
    }

    private PublishOutbox task(UUID taskId) {
        return publicationRepository.findOutbox(taskId).orElseThrow();
    }

    private PublishOutbox latestTask(String versionId) {
        return publicationRepository.findLatestForVersion(uuid(versionId)).orElseThrow();
    }

    private static UUID uuid(String value) {
        return UUID.fromString(value);
    }
}
