package com.pppp.argusgate.center.api;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.TransactionTimedOutException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/** Converts failures into safe bodies; no configuration, token or external error is echoed. */
@RestControllerAdvice
public class ApiExceptionHandler {

    private static final Logger LOG = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<ApiError> api(ApiException exception, HttpServletRequest request) {
        return ResponseEntity.status(exception.status()).body(new ApiError(exception.code(),
                exception.getMessage(), RequestContext.requestId(request), exception.field()));
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ApiError> typeMismatch(MethodArgumentTypeMismatchException exception,
                                                 HttpServletRequest request) {
        String field = exception.getName() == null ? "$" : exception.getName();
        if ("page".equals(field) || "size".equals(field)) {
            field = "$." + field;
        }
        return error(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "request is invalid", field, request);
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MissingServletRequestParameterException.class})
    public ResponseEntity<ApiError> unreadable(Exception exception, HttpServletRequest request) {
        return error(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "request is invalid", "$", request);
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ApiError> notFound(NoResourceFoundException exception, HttpServletRequest request) {
        return error(HttpStatus.NOT_FOUND, "NOT_FOUND", "resource not found", null, request);
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ApiError> method(HttpRequestMethodNotSupportedException exception,
                                           HttpServletRequest request) {
        return error(HttpStatus.METHOD_NOT_ALLOWED, "METHOD_NOT_ALLOWED", "method not allowed", null, request);
    }

    @ExceptionHandler({DataAccessException.class, CannotCreateTransactionException.class,
            TransactionSystemException.class, TransactionTimedOutException.class})
    public ResponseEntity<ApiError> infrastructure(Exception exception, HttpServletRequest request) {
        if (!isInfrastructureFailure(exception)) {
            return unexpected(exception, request);
        }
        LOG.warn("Management request infrastructure unavailable: {}", exception.getClass().getSimpleName());
        ApiException safe = ApiException.infrastructure();
        return ResponseEntity.status(safe.status()).body(new ApiError(safe.code(), safe.getMessage(),
                RequestContext.requestId(request), null));
    }

    private static boolean isInfrastructureFailure(Throwable failure) {
        if (failure instanceof TransactionSystemException) {
            return hasInfrastructureCause(failure, 0,
                    Collections.newSetFromMap(new IdentityHashMap<>()));
        }
        return isInfrastructureType(failure);
    }

    private static boolean hasInfrastructureCause(Throwable failure, int depth, Set<Throwable> seen) {
        if (failure == null || depth > 16 || !seen.add(failure)) {
            return false;
        }
        if (isInfrastructureType(failure)) {
            return true;
        }
        if (failure instanceof TransactionSystemException transaction
                && hasInfrastructureCause(transaction.getApplicationException(), depth + 1, seen)) {
            return true;
        }
        if (hasInfrastructureCause(failure.getCause(), depth + 1, seen)) {
            return true;
        }
        for (Throwable suppressed : failure.getSuppressed()) {
            if (hasInfrastructureCause(suppressed, depth + 1, seen)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isInfrastructureType(Throwable failure) {
        return failure instanceof DataAccessResourceFailureException
                || failure instanceof CannotCreateTransactionException
                || failure instanceof TransactionTimedOutException;
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiError> unexpected(Exception exception, HttpServletRequest request) {
        LOG.warn("Unhandled management request failure: {}", exception.getClass().getSimpleName());
        return error(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", "internal server error", null, request);
    }

    private static ResponseEntity<ApiError> error(HttpStatus status, String code, String message,
                                                  String field, HttpServletRequest request) {
        return ResponseEntity.status(status).body(new ApiError(code, message,
                RequestContext.requestId(request), field));
    }
}
