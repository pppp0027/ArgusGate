package com.pppp.argusgate.center;

import com.pppp.argusgate.center.api.ApiError;
import com.pppp.argusgate.center.api.ApiExceptionHandler;
import com.pppp.argusgate.center.api.RequestContext;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.TransactionTimedOutException;

import static org.assertj.core.api.Assertions.assertThat;

class ApiExceptionHandlerTest {

    private final ApiExceptionHandler handler = new ApiExceptionHandler();

    @Test
    void infrastructureFailuresMapToSafeServiceUnavailableWithoutInternalDetails() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(RequestContext.REQUEST_ID_ATTRIBUTE, "request-1");
        for (Exception exception : new Exception[] {
                new DataAccessResourceFailureException("password=secret jdbc:postgresql://private SQL"),
                new CannotCreateTransactionException("password=secret jdbc:postgresql://private SQL"),
                new TransactionSystemException("password=secret jdbc:postgresql://private SQL"),
                new TransactionTimedOutException("password=secret jdbc:postgresql://private SQL")}) {
            ResponseEntity<ApiError> response = handler.infrastructure(exception, request);

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            assertThat(response.getBody().code()).isEqualTo("INFRASTRUCTURE_UNAVAILABLE");
            assertThat(response.getBody().message()).isEqualTo("service is temporarily unavailable");
            assertThat(response.getBody().field()).isNull();
            assertThat(response.getBody().message()).doesNotContain("secret", "jdbc", "private", "SQL");
        }
    }
}
