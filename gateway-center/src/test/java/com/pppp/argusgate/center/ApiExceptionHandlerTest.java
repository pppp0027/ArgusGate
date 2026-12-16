package com.pppp.argusgate.center;

import java.sql.SQLException;
import java.util.List;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.pppp.argusgate.center.api.ApiError;
import com.pppp.argusgate.center.api.ApiExceptionHandler;
import com.pppp.argusgate.center.api.RequestContext;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.TypeMismatchDataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.TransactionTimedOutException;

import static org.assertj.core.api.Assertions.assertThat;

class ApiExceptionHandlerTest {

    private final ApiExceptionHandler handler = new ApiExceptionHandler();

    @Test
    void infrastructureFailuresMapToSafeServiceUnavailableWithoutInternalDetails() {
        MockHttpServletRequest request = request();
        for (Exception exception : new Exception[] {
                new DataAccessResourceFailureException("password=secret jdbc:postgresql://private SQL"),
                new CannotGetJdbcConnectionException("password=secret jdbc:postgresql://private SQL"),
                new CannotCreateTransactionException("password=secret jdbc:postgresql://private SQL"),
                new TransactionTimedOutException("password=secret jdbc:postgresql://private SQL"),
                new TransactionSystemException("password=secret jdbc:postgresql://private SQL",
                        new DataAccessResourceFailureException("password=secret inner")),
                new TransactionSystemException("outer", new TransactionSystemException("inner",
                        new CannotCreateTransactionException(
                                "password=secret jdbc:postgresql://private SQL"))),
                rollbackFailure(new SQLException("password=secret connection closed"),
                        new DataAccessResourceFailureException("password=secret jdbc:postgresql://private SQL")),
                rollbackFailure(new SQLException("password=secret connection closed"),
                        new CannotCreateTransactionException("password=secret jdbc:postgresql://private SQL"))}) {
            ResponseEntity<ApiError> response = handler.infrastructure(exception, request);

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            assertThat(response.getBody().code()).isEqualTo("INFRASTRUCTURE_UNAVAILABLE");
            assertThat(response.getBody().message()).isEqualTo("service is temporarily unavailable");
            assertThat(response.getBody().field()).isNull();
            assertThat(response.getBody().message()).doesNotContain("secret", "jdbc", "private", "SQL");
        }
    }

    @Test
    void unclassifiedTransactionSystemExceptionReturnsInternalErrorAndLogsClassName() {
        Logger logger = (Logger) LoggerFactory.getLogger(ApiExceptionHandler.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            MockHttpServletRequest request = request();
            for (Exception exception : new Exception[] {
                    new TransactionSystemException("password=secret jdbc:postgresql://private SQL"),
                    new TransactionSystemException("password=secret jdbc:postgresql://private SQL",
                            new IllegalStateException("password=secret cause")),
                    new TransactionSystemException("password=secret jdbc:postgresql://private SQL",
                            new DataIntegrityViolationException("password=secret constraint")),
                    rollbackFailure(new SQLException("password=secret connection closed"),
                            new DataIntegrityViolationException("password=secret constraint")),
                    rollbackFailure(new SQLException("password=secret connection closed"),
                            new IllegalStateException("password=secret application"))}) {
                ResponseEntity<ApiError> response = handler.infrastructure(exception, request);

                assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
                assertThat(response.getBody().code()).isEqualTo("INTERNAL_ERROR");
                assertThat(response.getBody().message()).isEqualTo("internal server error");
                assertThat(response.getBody().field()).isNull();
            }
            List<String> logs = appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
            assertThat(logs).hasSize(5).allSatisfy(log ->
                    assertThat(log).contains("Unhandled management request failure: TransactionSystemException")
                            .doesNotContain("secret", "jdbc", "private", "SQL"));
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void dataIntegrityAndSqlFailuresAreNotMappedToServiceUnavailable() {
        Logger logger = (Logger) LoggerFactory.getLogger(ApiExceptionHandler.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            MockHttpServletRequest request = request();
            Exception[] exceptions = {
                    new DataIntegrityViolationException("password=secret jdbc:postgresql://private SQL"),
                    new DuplicateKeyException("password=secret jdbc:postgresql://private SQL"),
                    new BadSqlGrammarException("task", "SELECT secret",
                            new SQLException("password=secret jdbc:postgresql://private SQL")),
                    new TypeMismatchDataAccessException("password=secret jdbc:postgresql://private SQL")};
            for (Exception exception : exceptions) {
                ResponseEntity<ApiError> response = handler.infrastructure(exception, request);

                assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
                assertThat(response.getBody().code()).isEqualTo("INTERNAL_ERROR");
                assertThat(response.getBody().message()).isEqualTo("internal server error");
                assertThat(response.getBody().field()).isNull();
                assertThat(response.getBody().message()).doesNotContain("secret", "jdbc", "private", "SQL");
            }
            List<String> logs = appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
            assertThat(logs).hasSize(4).allSatisfy(log -> assertThat(log)
                    .contains("Unhandled management request failure:")
                    .doesNotContain("secret", "jdbc", "private", "SQL"));
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    private static TransactionSystemException rollbackFailure(Throwable cause, Throwable applicationException) {
        TransactionSystemException exception = new TransactionSystemException(
                "Could not roll back transaction: password=secret jdbc:postgresql://private SQL", cause);
        exception.initApplicationException(applicationException);
        return exception;
    }

    private static MockHttpServletRequest request() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(RequestContext.REQUEST_ID_ATTRIBUTE, "request-1");
        return request;
    }
}
