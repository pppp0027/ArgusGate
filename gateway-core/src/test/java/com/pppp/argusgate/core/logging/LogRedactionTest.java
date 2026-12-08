package com.pppp.argusgate.core.logging;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.PatternLayout;
import ch.qos.logback.classic.spi.LoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxy;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies the console logging pattern actually configured by both deployables.
 * Third-party clients such as the Nacos client can put credentials in log messages.
 */
class LogRedactionTest {

    private static final Path ROOT = repositoryRoot();

    @Test
    void bothDeployablesRedactCredentialsBeforeConsoleOutput() throws Exception {
        for (String module : List.of("gateway-core", "demo-provider")) {
            String pattern = consolePattern(module);
            assertThat(pattern).as("%s console pattern", module)
                    .contains("accessToken", "<redacted>");

            String line = render(pattern, "Send request fail, request=ConfigBatchListenRequest{headers={"
                    + "accessToken=FAKE_ACCESS_TOKEN_123456, charset=UTF-8, "
                    + "Client-RequestToken=FAKE_REQUEST_TOKEN_KEEP}, requestId='test-request'} "
                    + "token=FAKE_GENERIC_TOKEN_123456 password=FAKE_PASSWORD_987654 "
                    + "X-Api-Key=FAKE_API_KEY_123456 Authorization: Bearer FAKE_BEARER_TOKEN_abcdef");

            assertThat(line).as("%s redacted output", module)
                    .doesNotContain("FAKE_ACCESS_TOKEN_123456")
                    .doesNotContain("FAKE_GENERIC_TOKEN_123456")
                    .doesNotContain("FAKE_PASSWORD_987654")
                    .doesNotContain("FAKE_API_KEY_123456")
                    .doesNotContain("FAKE_BEARER_TOKEN_abcdef")
                    .contains("accessToken=<redacted>")
                    .contains("token=<redacted>")
                    .contains("password=<redacted>")
                    .contains("X-Api-Key=<redacted>")
                    .contains("Bearer <redacted>")
                    .contains("Client-RequestToken=FAKE_REQUEST_TOKEN_KEEP");
        }
    }

    @Test
    void bothDeployablesRedactCredentialsInExceptionMessages() throws Exception {
        for (String module : List.of("gateway-core", "demo-provider")) {
            String line = render(consolePattern(module), "request failed",
                    new IllegalStateException("upstream rejected accessToken=FAKE_EXCEPTION_TOKEN_123456"));

            assertThat(line).as("%s exception output", module)
                    .doesNotContain("FAKE_EXCEPTION_TOKEN_123456")
                    .contains("accessToken=<redacted>");
        }
    }

    @Test
    void bothDeployablesKeepOrdinaryAccessLogMessagesUnchanged() throws Exception {
        String accessLog = "access traceId=abc configVersion=1 method=GET path=/api/demo/echo "
                + "routeId=demo-http upstreamService=demo-provider upstreamInstance=127.0.0.1:8082 "
                + "upstreamAttempts=1 circuitState=disabled circuitOutcome=not_applicable status=200 "
                + "durationMs=12 apiKeyId=local-demo owner=local errorCode=- authFailure=- "
                + "rateLimitOutcome=not_applicable rateLimitDimension=- rateLimitRemaining=-";

        for (String module : List.of("gateway-core", "demo-provider")) {
            String line = render(consolePattern(module), accessLog);
            assertThat(line).as("%s access log", module)
                    .contains(accessLog)
                    .doesNotContain("<redacted>");
        }
    }

    private static String consolePattern(String module) throws IOException {
        Path file = ROOT.resolve(module).resolve("src/main/resources/application.yml");
        try (InputStream input = Files.newInputStream(file)) {
            Map<String, Object> root = new Yaml(new SafeConstructor(new LoaderOptions())).load(input);
            @SuppressWarnings("unchecked")
            Map<String, Object> logging = (Map<String, Object>) root.get("logging");
            @SuppressWarnings("unchecked")
            Map<String, Object> pattern = (Map<String, Object>) logging.get("pattern");
            Object console = pattern.get("console");
            assertThat(console).as("logging.pattern.console in %s", file).isInstanceOf(String.class);
            return (String) console;
        }
    }

    private static String render(String pattern, String message) {
        return render(pattern, message, null);
    }

    private static String render(String pattern, String message, Throwable throwable) {
        LoggerContext context = new LoggerContext();
        PatternLayout layout = new PatternLayout();
        layout.setContext(context);
        layout.setPattern(pattern);
        layout.start();
        try {
            assertThat(layout.isStarted()).as("pattern %s", pattern).isTrue();
            LoggingEvent event = new LoggingEvent();
            event.setLoggerContext(context);
            event.setLoggerName("com.alibaba.nacos.common.remote.client");
            event.setLevel(Level.ERROR);
            event.setThreadName("test");
            event.setTimeStamp(System.currentTimeMillis());
            event.setMessage(message);
            if (throwable != null) {
                event.setThrowableProxy(new ThrowableProxy(throwable));
            }
            return layout.doLayout(event);
        } finally {
            layout.stop();
            context.stop();
        }
    }

    private static Path repositoryRoot() {
        Path candidate = Path.of("").toAbsolutePath().normalize();
        while (candidate != null) {
            if (Files.isRegularFile(candidate.resolve("pom.xml"))
                    && Files.isRegularFile(candidate.resolve("gateway-core/Dockerfile"))
                    && Files.isRegularFile(candidate.resolve("deploy/docker-compose.yml"))) {
                return candidate;
            }
            candidate = candidate.getParent();
        }
        throw new IllegalStateException("cannot locate repository root from " + Path.of("").toAbsolutePath());
    }
}
