package com.pppp.argusgate.core.invoker;

import java.io.IOException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;

import com.pppp.argusgate.core.resilience.AttemptFailureKind;

/** Maps JDK HTTP client failures to the framework-neutral attempt categories. */
public final class UpstreamFailureClassifier {

    private UpstreamFailureClassifier() {
    }

    public static AttemptFailureKind classify(Throwable failure) {
        Throwable cause = unwrap(failure);
        if (cause instanceof UpstreamCallException call) {
            return call.kind();
        }
        if (cause instanceof CancellationException) {
            return AttemptFailureKind.CANCELLED;
        }
        if (cause instanceof HttpConnectTimeoutException) {
            return AttemptFailureKind.CONNECT_TIMEOUT;
        }
        if (cause instanceof HttpTimeoutException || cause instanceof TimeoutException) {
            return AttemptFailureKind.RESPONSE_TIMEOUT;
        }
        if (cause instanceof IOException) {
            // DNS, refused connections, TLS handshakes and transport resets all prevent a usable
            // response; they are upstream failures rather than gateway configuration errors.
            return AttemptFailureKind.CONNECT_FAILURE;
        }
        return AttemptFailureKind.INTERNAL;
    }

    private static Throwable unwrap(Throwable failure) {
        Throwable cause = failure;
        while ((cause instanceof CompletionException || cause instanceof ExecutionException)
                && cause.getCause() != null) {
            cause = cause.getCause();
        }
        return cause;
    }
}
