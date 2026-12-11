package com.pppp.argusgate.center.audit;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.SimpleTransactionStatus;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AuditServiceTest {

    private final AuditRepository repository = mock(AuditRepository.class);
    private final PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
    private final SimpleTransactionStatus transaction = new SimpleTransactionStatus();
    private final Clock clock = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);
    private final AuditService service = new AuditService(repository, clock, manager);

    @BeforeEach
    void transactionStarts() {
        when(manager.getTransaction(any())).thenReturn(transaction);
    }

    @Test
    void rejectedAuditCommitsInAnIndependentTransaction() {
        reject();

        verify(manager).getTransaction(org.mockito.ArgumentMatchers.argThat(definition ->
                definition.getPropagationBehavior() == TransactionDefinition.PROPAGATION_REQUIRES_NEW));
        verify(repository).append(any(), eq(clock.instant()), eq("tester"), eq(AuditEvent.CREATE_DRAFT),
                eq(null), eq(null), eq(AuditEvent.REJECTED), eq("request-1"), eq("INVALID_REQUEST"));
        verify(manager).commit(transaction);
    }

    @Test
    void transactionBeginFailureDoesNotReplaceRejection() {
        when(manager.getTransaction(any())).thenThrow(new CannotCreateTransactionException("private database URL"));

        assertThatCode(this::reject).doesNotThrowAnyException();
        verifyNoInteractions(repository);
    }

    @Test
    void appendFailureRollsBackAndOnlyLogsSafeMetadata() {
        String sensitive = "password=FAKE_PRIVATE_PASSWORD jdbc:postgresql://private-host/private-db";
        doThrow(new DataAccessResourceFailureException(sensitive)).when(repository)
                .append(any(), any(), any(), any(), any(), any(), any(), any(), any());
        Logger logger = (Logger) LoggerFactory.getLogger(AuditService.class);
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        logger.addAppender(logs);
        try {
            assertThatCode(this::reject).doesNotThrowAnyException();

            verify(manager).rollback(transaction);
            assertThat(logs.list).hasSize(1);
            ILoggingEvent event = logs.list.get(0);
            assertThat(event.getFormattedMessage()).contains("CREATE_DRAFT", "request-1",
                    "DataAccessResourceFailureException").doesNotContain(sensitive, "FAKE_PRIVATE_PASSWORD", "jdbc:");
            assertThat(event.getThrowableProxy()).isNull();
        } finally {
            logger.detachAppender(logs);
            logs.stop();
        }
    }

    @Test
    void transactionCommitFailureDoesNotReplaceRejection() {
        doThrow(new TransactionSystemException("private commit detail")).when(manager).commit(transaction);

        assertThatCode(this::reject).doesNotThrowAnyException();
    }

    @Test
    void successfulBusinessAuditFailureStillPropagatesToItsTransaction() {
        doThrow(new DataAccessResourceFailureException("private detail")).when(repository)
                .append(any(), any(), any(), any(), any(), any(), any(), any(), any());

        assertThatThrownBy(() -> service.record("tester", AuditEvent.CREATE_DRAFT, null, null,
                AuditEvent.SUCCEEDED, "request-1", null)).isInstanceOf(DataAccessResourceFailureException.class);
        verifyNoInteractions(manager);
    }

    private void reject() {
        service.recordRejected("tester", AuditEvent.CREATE_DRAFT, null, null, "request-1", "INVALID_REQUEST");
    }
}
