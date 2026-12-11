package com.pppp.argusgate.center.logging;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.PatternLayout;
import ch.qos.logback.classic.spi.LoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import static org.assertj.core.api.Assertions.assertThat;

class LogRedactionTest {

    @ParameterizedTest
    @ValueSource(strings = {"accessToken", "refreshToken", "token", "password", "secret", "secretKey",
            "clientSecret", "apiKey", "api-key", "api_key", "X-Api-Key"})
    void configuredConsoleRedactsCredentialsInMessagesAndExceptions(String field) throws Exception {
        String message = "request failed " + field + "=FAKE_MESSAGE_CREDENTIAL, charset=UTF-8";
        Throwable failure = new IllegalStateException(field + "=FAKE_EXCEPTION_CREDENTIAL");

        String output = render(message, failure);

        assertThat(output).contains(field + "=<redacted>", "charset=UTF-8")
                .doesNotContain("FAKE_MESSAGE_CREDENTIAL", "FAKE_EXCEPTION_CREDENTIAL");
    }

    @Test
    void configuredConsoleRedactsBearerCredentialsInMessagesAndExceptions() throws Exception {
        String output = render("Authorization: Bearer FAKE_MESSAGE_BEARER",
                new IllegalStateException("upstream authorization Bearer FAKE_EXCEPTION_BEARER"));

        assertThat(output).contains("Bearer <redacted>")
                .doesNotContain("FAKE_MESSAGE_BEARER", "FAKE_EXCEPTION_BEARER");
    }

    @Test
    void configuredConsoleKeepsCorrelationIdentifiersAndOrdinaryMessages() throws Exception {
        String message = "requestId=request-1 Client-RequestToken=KEEP_CORRELATION apiKeyId=local-demo "
                + "stateRevision=2 status=PENDING";

        assertThat(render(message, new IllegalStateException("Client-RequestToken=KEEP_EXCEPTION_CORRELATION")))
                .contains(message, "Client-RequestToken=KEEP_EXCEPTION_CORRELATION")
                .doesNotContain("<redacted>");
    }

    private static String render(String message, Throwable failure) throws IOException {
        LoggerContext context = new LoggerContext();
        PatternLayout layout = new PatternLayout();
        layout.setContext(context);
        layout.setPattern(consolePattern());
        layout.start();
        try {
            assertThat(layout.isStarted()).isTrue();
            LoggingEvent event = new LoggingEvent();
            event.setLoggerContext(context);
            event.setLoggerName("com.alibaba.nacos.common.remote.client");
            event.setLevel(Level.ERROR);
            event.setThreadName("test");
            event.setTimeStamp(System.currentTimeMillis());
            event.setMessage(message);
            event.setThrowableProxy(new ThrowableProxy(failure));
            return layout.doLayout(event);
        } finally {
            layout.stop();
            context.stop();
        }
    }

    private static String consolePattern() throws IOException {
        Path root = Path.of("").toAbsolutePath().normalize();
        while (root != null) {
            Path file = root.resolve("gateway-center/src/main/resources/application.yml");
            if (Files.isRegularFile(file)) {
                try (var reader = Files.newBufferedReader(file)) {
                    Map<?, ?> yaml = new Yaml(new SafeConstructor(new LoaderOptions())).load(reader);
                    Map<?, ?> logging = (Map<?, ?>) yaml.get("logging");
                    Map<?, ?> pattern = (Map<?, ?>) logging.get("pattern");
                    assertThat(pattern.get("console")).isInstanceOf(String.class);
                    return (String) pattern.get("console");
                }
            }
            root = root.getParent();
        }
        throw new IllegalStateException("cannot locate center production logging configuration");
    }
}
