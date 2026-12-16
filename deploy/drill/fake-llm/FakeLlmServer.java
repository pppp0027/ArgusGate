import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Local controllable OpenAI-compatible Chat Completions provider for deployment drills only.
 * It never ships in a production module, never logs Authorization, and keeps bounded concurrency.
 */
public final class FakeLlmServer {
    private static final int MAX_REQUEST_BYTES = 1024 * 1024;
    private static final int MAX_RESPONSE_BYTES = 3 * 1024 * 1024;
    private static final Pattern MODEL = Pattern.compile("\"model\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");
    private static final Pattern STREAM = Pattern.compile("\"stream\"\\s*:\\s*(true|false)");

    private final String providerId;
    private final String configuredModel;
    private final byte[] expectedKey;
    private final int port;
    private final Semaphore permits;
    private final Map<String, ModelCounters> models = new ConcurrentHashMap<>();
    private final LongAdder unauthorized = new LongAdder();
    private final LongAdder totalRequests = new LongAdder();
    private final LongAdder activeRequests = new LongAdder();
    private final AtomicInteger sequence = new AtomicInteger();

    private volatile State state = State.defaults();
    private volatile HttpServer server;
    private volatile ExecutorService executor;

    FakeLlmServer(String providerId, String configuredModel, String apiKey, int port, int maxConcurrent) {
        if (providerId.isBlank() || configuredModel.isBlank() || apiKey.isBlank()) {
            throw new IllegalArgumentException("provider id, model and api key are required");
        }
        this.providerId = providerId;
        this.configuredModel = configuredModel;
        this.expectedKey = ("Bearer " + apiKey).getBytes(StandardCharsets.UTF_8);
        this.port = port;
        this.permits = new Semaphore(maxConcurrent, true);
    }

    public static void main(String[] args) throws Exception {
        String providerId = env("FAKE_LLM_PROVIDER_ID", "primary");
        String model = env("FAKE_LLM_MODEL", "model-a");
        String apiKey = System.getenv("FAKE_LLM_API_KEY");
        if (apiKey == null || apiKey.isBlank()) {
            System.err.println("FAKE_LLM_API_KEY is required");
            System.exit(2);
        }
        int port = Integer.parseInt(env("FAKE_LLM_PORT", "8088"));
        int maxConcurrent = Integer.parseInt(env("FAKE_LLM_MAX_CONCURRENCY", "64"));
        if (maxConcurrent < 1 || maxConcurrent > 4096) {
            throw new IllegalArgumentException("FAKE_LLM_MAX_CONCURRENCY out of range");
        }
        new FakeLlmServer(providerId, model, apiKey, port, maxConcurrent).serve();
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }

    private void serve() throws Exception {
        HttpServer http = HttpServer.create(new InetSocketAddress("0.0.0.0", port), 64);
        ThreadFactory factory = runnable -> {
            Thread thread = new Thread(runnable, "fake-llm-worker");
            thread.setDaemon(true);
            return thread;
        };
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(64, Math.max(8, permits.availablePermits() * 2)), factory);
        http.createContext("/v1/chat/completions", this::handleChat);
        http.createContext("/_drill/stats", this::handleStats);
        http.createContext("/_drill/state", this::handleState);
        http.createContext("/_drill/reset", this::handleReset);
        http.setExecutor(pool);
        this.server = http;
        this.executor = pool;
        CountDownLatch stopped = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            log("event=shutdown");
            try {
                http.stop(1);
            } catch (RuntimeException ignored) {
            }
            pool.shutdownNow();
            try {
                pool.awaitTermination(1, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            stopped.countDown();
        }, "fake-llm-shutdown"));
        http.start();
        log("event=started port=" + port + " model=" + configuredModel);
        stopped.await();
    }

    private void handleChat(HttpExchange exchange) throws IOException {
        boolean permit = false;
        String model = configuredModel;
        ModelCounters counters = null;
        try {
            if (!"POST".equals(exchange.getRequestMethod())
                    || !"/v1/chat/completions".equals(exchange.getRequestURI().getPath())) {
                respondError(exchange, 405, "method_not_allowed");
                return;
            }
            if (!authorized(exchange.getRequestHeaders())) {
                unauthorized.increment();
                respondError(exchange, 401, "unauthorized");
                return;
            }
            byte[] body = readLimited(exchange.getRequestBody(), MAX_REQUEST_BYTES);
            if (body == null) {
                respondError(exchange, 413, "request_too_large");
                return;
            }
            if (!permits.tryAcquire()) {
                respondError(exchange, 503, "concurrency_limit");
                return;
            }
            permit = true;
            String text = new String(body, StandardCharsets.UTF_8);
            Matcher modelMatcher = MODEL.matcher(text);
            if (modelMatcher.find()) {
                model = modelMatcher.group(1);
            }
            Matcher streamMatcher = STREAM.matcher(text);
            boolean stream = streamMatcher.find() && Boolean.parseBoolean(streamMatcher.group(1));
            counters = models.computeIfAbsent(model, ignored -> new ModelCounters());
            counters.requests.increment();
            totalRequests.increment();
            activeRequests.increment();
            State snapshot = state;
            log("event=request model=" + safeToken(model) + " stream=" + stream);
            int status = snapshot.status;
            if (status != 200) {
                counters.failedStatus.increment();
                respondProviderError(exchange, snapshot, model, stream);
                log("event=response model=" + safeToken(model) + " stream=" + stream + " status=" + status);
                return;
            }
            if (snapshot.firstByteDelayMs > 0) {
                sleep(snapshot.firstByteDelayMs);
            }
            if (stream) {
                serveStream(exchange, snapshot, model, counters);
            } else {
                serveJson(exchange, snapshot, model, counters);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            if (counters != null) {
                counters.cancelled.increment();
            }
            safeClose(exchange);
        } catch (IOException disconnected) {
            if (counters != null) {
                counters.cancelled.increment();
            }
            safeClose(exchange);
        } catch (RuntimeException unexpected) {
            if (counters != null) {
                counters.cancelled.increment();
            }
            safeClose(exchange);
        } finally {
            if (permit) {
                activeRequests.decrement();
                permits.release();
            }
        }
    }

    private void serveJson(HttpExchange exchange, State snapshot, String model, ModelCounters counters)
            throws IOException, InterruptedException {
        String content = "x".repeat(snapshot.contentBytes);
        StringBuilder body = new StringBuilder(256 + content.length());
        body.append("{\"id\":\"chatcmpl-fake-").append(sequence.incrementAndGet())
                .append("\",\"object\":\"chat.completion\",\"created\":").append(Instant.now().getEpochSecond())
                .append(",\"model\":\"").append(jsonEscape(model))
                .append("\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"")
                .append(content).append("\"},\"finish_reason\":\"stop\"}]");
        if (!snapshot.omitUsage) {
            appendUsage(body, snapshot);
        }
        body.append('}');
        byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_RESPONSE_BYTES) {
            respondError(exchange, 500, "response_too_large");
            counters.failedStatus.increment();
            return;
        }
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        counters.firstByteWritten.increment();
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
            out.flush();
        }
        counters.completed.increment();
        log("event=response model=" + safeToken(model) + " stream=false status=200");
    }

    private void serveStream(HttpExchange exchange, State snapshot, String model, ModelCounters counters)
            throws IOException, InterruptedException {
        Headers headers = exchange.getResponseHeaders();
        headers.set("Content-Type", "text/event-stream");
        headers.set("Cache-Control", "no-cache");
        headers.set("Connection", "close");
        exchange.sendResponseHeaders(200, 0);
        if ("BEFORE_FIRST_EVENT".equals(snapshot.disconnectMode)) {
            counters.droppedBeforeFirstEvent.increment();
            exchange.close();
            log("event=response model=" + safeToken(model) + " stream=true outcome=before_first_event");
            return;
        }
        try (OutputStream out = exchange.getResponseBody()) {
            boolean firstEvent = false;
            for (int index = 0; index < snapshot.streamEvents; index++) {
                if (index > 0 && snapshot.eventIntervalMs > 0) {
                    sleep(snapshot.eventIntervalMs);
                }
                String chunk = "{\"id\":\"chatcmpl-fake-" + sequence.incrementAndGet()
                        + "\",\"object\":\"chat.completion.chunk\",\"created\":" + Instant.now().getEpochSecond()
                        + ",\"model\":\"" + jsonEscape(model)
                        + "\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\""
                        + "x".repeat(snapshot.contentBytes)
                        + "\"},\"finish_reason\":null}]}";
                writeEvent(out, chunk);
                if (!firstEvent) {
                    firstEvent = true;
                    counters.firstEventWritten.increment();
                }
                if ("AFTER_EVENTS".equals(snapshot.disconnectMode)
                        && index + 1 >= snapshot.disconnectAfterEvents) {
                    counters.disconnectedAfterEvents.increment();
                    exchange.close();
                    log("event=response model=" + safeToken(model) + " stream=true outcome=after_events");
                    return;
                }
                if (index == 0 && snapshot.heartbeat) {
                    out.write(": keepalive\n\n".getBytes(StandardCharsets.UTF_8));
                    out.flush();
                }
            }
            if (!snapshot.omitUsage) {
                StringBuilder usageEvent = new StringBuilder(180);
                usageEvent.append("{\"id\":\"chatcmpl-fake-").append(sequence.incrementAndGet())
                        .append("\",\"object\":\"chat.completion.chunk\",\"created\":")
                        .append(Instant.now().getEpochSecond()).append(",\"model\":\"")
                        .append(jsonEscape(model)).append("\",\"choices\":[]");
                appendUsage(usageEvent, snapshot);
                usageEvent.append('}');
                writeEvent(out, usageEvent.toString());
            }
            out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
            out.flush();
        }
        counters.completed.increment();
        log("event=response model=" + safeToken(model) + " stream=true status=200");
    }

    private static void writeEvent(OutputStream out, String data) throws IOException {
        out.write(("data: " + data + "\n\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private static void appendUsage(StringBuilder out, State state) {
        out.append(",\"usage\":{\"prompt_tokens\":").append(state.promptTokens)
                .append(",\"completion_tokens\":").append(state.completionTokens)
                .append(",\"total_tokens\":").append(state.promptTokens + state.completionTokens).append('}');
    }

    private void respondProviderError(HttpExchange exchange, State snapshot, String model, boolean stream)
            throws IOException {
        StringBuilder body = new StringBuilder(200);
        body.append("{\"error\":{\"message\":\"fake provider error\",\"type\":\"fake_error\",\"code\":\"fake_")
                .append(snapshot.status).append("\"}");
        if (snapshot.errorWithUsage) {
            appendUsage(body, snapshot);
        }
        body.append('}');
        byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(snapshot.status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
            out.flush();
        }
        log("event=response model=" + safeToken(model) + " stream=" + stream + " status=" + snapshot.status);
    }

    private void handleStats(HttpExchange exchange) throws IOException {
        if (!"GET".equals(exchange.getRequestMethod())) {
            respondError(exchange, 405, "method_not_allowed");
            return;
        }
        StringBuilder out = new StringBuilder(512);
        out.append("{\"provider\":\"").append(jsonEscape(providerId))
                .append("\",\"model\":\"").append(jsonEscape(configuredModel))
                .append("\",\"requests\":").append(totalRequests.sum())
                .append(",\"active_requests\":").append(activeRequests.sum())
                .append(",\"unauthorized_requests\":").append(unauthorized.sum())
                .append(",\"models\":{");
        boolean first = true;
        for (Map.Entry<String, ModelCounters> entry : models.entrySet()) {
            if (!first) {
                out.append(',');
            }
            first = false;
            ModelCounters value = entry.getValue();
            out.append('"').append(jsonEscape(entry.getKey())).append("\":{")
                    .append("\"requests\":").append(value.requests.sum())
                    .append(",\"completed\":").append(value.completed.sum())
                    .append(",\"first_event_written\":").append(value.firstEventWritten.sum())
                    .append(",\"first_byte_written\":").append(value.firstByteWritten.sum())
                    .append(",\"dropped_before_first_event\":").append(value.droppedBeforeFirstEvent.sum())
                    .append(",\"disconnected_after_events\":").append(value.disconnectedAfterEvents.sum())
                    .append(",\"failed_status\":").append(value.failedStatus.sum())
                    .append(",\"cancelled\":").append(value.cancelled.sum()).append('}');
        }
        out.append("}}");
        respondJson(exchange, 200, out.toString());
    }

    private void handleState(HttpExchange exchange) throws IOException {
        if ("GET".equals(exchange.getRequestMethod())) {
            State snapshot = state;
            respondJson(exchange, 200, snapshot.toJson());
            return;
        }
        if (!"POST".equals(exchange.getRequestMethod())) {
            respondError(exchange, 405, "method_not_allowed");
            return;
        }
        byte[] body = readLimited(exchange.getRequestBody(), 8192);
        if (body == null) {
            respondError(exchange, 413, "request_too_large");
            return;
        }
        try {
            Map<String, String> form = parseForm(new String(body, StandardCharsets.UTF_8));
            State next = state.apply(form);
            state = next;
            respondJson(exchange, 200, next.toJson());
        } catch (IllegalArgumentException invalid) {
            respondError(exchange, 400, "invalid_state");
        }
    }

    private void handleReset(HttpExchange exchange) throws IOException {
        if (!"POST".equals(exchange.getRequestMethod())) {
            respondError(exchange, 405, "method_not_allowed");
            return;
        }
        byte[] body = readLimited(exchange.getRequestBody(), 8192);
        String mode = body == null ? "" : new String(body, StandardCharsets.UTF_8).trim();
        boolean all = mode.contains("all");
        if (all) {
            state = State.defaults();
        }
        models.clear();
        unauthorized.reset();
        totalRequests.reset();
        sequence.set(0);
        respondJson(exchange, 200, "{\"reset\":true,\"mode\":\"" + (all ? "all" : "stats") + "\"}");
    }

    private boolean authorized(Headers headers) {
        String value = headers.getFirst("Authorization");
        if (value == null) {
            return false;
        }
        return MessageDigest.isEqual(expectedKey, value.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] readLimited(InputStream input, int maximum) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int read;
        while ((read = input.read(buffer)) >= 0) {
            if (bytes.size() + read > maximum) {
                return null;
            }
            bytes.write(buffer, 0, read);
        }
        return bytes.toByteArray();
    }

    private static Map<String, String> parseForm(String body) {
        Map<String, String> values = new LinkedHashMap<>();
        if (body.isEmpty()) {
            return values;
        }
        for (String pair : body.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int separator = pair.indexOf('=');
            String key = separator < 0 ? pair : pair.substring(0, separator);
            String value = separator < 0 ? "" : pair.substring(separator + 1);
            values.put(URLDecoder.decode(key, StandardCharsets.UTF_8),
                    URLDecoder.decode(value, StandardCharsets.UTF_8));
        }
        return values;
    }

    private static void respondJson(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static void respondError(HttpExchange exchange, int status, String code) throws IOException {
        respondJson(exchange, status, "{\"error\":{\"message\":\"fake provider error\",\"code\":\"" + code + "\"}}");
    }

    private static void safeClose(HttpExchange exchange) {
        try {
            exchange.close();
        } catch (RuntimeException ignored) {
        }
    }

    private static void sleep(long millis) throws InterruptedException {
        if (millis > 0) {
            Thread.sleep(millis);
        }
    }

    private static String safeToken(String value) {
        if (value == null) {
            return "-";
        }
        StringBuilder out = new StringBuilder(Math.min(value.length(), 128));
        for (int i = 0; i < Math.min(value.length(), 128); i++) {
            char ch = value.charAt(i);
            out.append(ch > 0x20 && ch < 0x7f && ch != '=' ? ch : '_');
        }
        return out.toString();
    }

    private static String jsonEscape(String value) {
        StringBuilder out = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            switch (ch) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (ch < 0x20) {
                        out.append(String.format("\\u%04x", (int) ch));
                    } else {
                        out.append(ch);
                    }
                }
            }
        }
        return out.toString();
    }

    private void log(String message) {
        System.out.println("fake-llm provider=" + safeToken(providerId) + " " + message);
        System.out.flush();
    }

    private static final class ModelCounters {
        final LongAdder requests = new LongAdder();
        final LongAdder completed = new LongAdder();
        final LongAdder firstEventWritten = new LongAdder();
        final LongAdder firstByteWritten = new LongAdder();
        final LongAdder droppedBeforeFirstEvent = new LongAdder();
        final LongAdder disconnectedAfterEvents = new LongAdder();
        final LongAdder failedStatus = new LongAdder();
        final LongAdder cancelled = new LongAdder();
    }

    private record State(int status, int firstByteDelayMs, int eventIntervalMs, int streamEvents,
                         int contentBytes, long promptTokens, long completionTokens, boolean omitUsage,
                         boolean heartbeat, boolean errorWithUsage, String disconnectMode,
                         int disconnectAfterEvents) {
        static State defaults() {
            return new State(200, 0, 0, 2, 16, 10, 5, false, false, false, "NONE", 0);
        }

        State apply(Map<String, String> form) {
            int nextStatus = status;
            int nextDelay = firstByteDelayMs;
            int nextInterval = eventIntervalMs;
            int nextEvents = streamEvents;
            int nextContent = contentBytes;
            long nextPrompt = promptTokens;
            long nextCompletion = completionTokens;
            boolean nextOmit = omitUsage;
            boolean nextHeartbeat = heartbeat;
            boolean nextErrorUsage = errorWithUsage;
            String nextDisconnect = disconnectMode;
            int nextDisconnectAfter = disconnectAfterEvents;
            for (Map.Entry<String, String> entry : form.entrySet()) {
                String value = entry.getValue();
                switch (entry.getKey()) {
                    case "status" -> nextStatus = intIn(value, 200, 599);
                    case "first_byte_delay_ms" -> nextDelay = intIn(value, 0, 120_000);
                    case "event_interval_ms" -> nextInterval = intIn(value, 0, 120_000);
                    case "stream_events" -> nextEvents = intIn(value, 0, 10_000);
                    case "content_bytes" -> nextContent = intIn(value, 0, MAX_RESPONSE_BYTES);
                    case "prompt_tokens" -> nextPrompt = longIn(value, 0, 1_000_000_000L);
                    case "completion_tokens" -> nextCompletion = longIn(value, 0, 1_000_000_000L);
                    case "omit_usage" -> nextOmit = bool(value);
                    case "heartbeat" -> nextHeartbeat = bool(value);
                    case "error_with_usage" -> nextErrorUsage = bool(value);
                    case "disconnect_mode" -> {
                        if (!"NONE".equals(value) && !"BEFORE_FIRST_EVENT".equals(value)
                                && !"AFTER_EVENTS".equals(value)) {
                            throw new IllegalArgumentException("invalid disconnect mode");
                        }
                        nextDisconnect = value;
                    }
                    case "disconnect_after_events" -> nextDisconnectAfter = intIn(value, 0, 100_000);
                    default -> throw new IllegalArgumentException("unknown state field");
                }
            }
            return new State(nextStatus, nextDelay, nextInterval, nextEvents, nextContent, nextPrompt,
                    nextCompletion, nextOmit, nextHeartbeat, nextErrorUsage, nextDisconnect, nextDisconnectAfter);
        }

        String toJson() {
            return "{\"status\":" + status
                    + ",\"first_byte_delay_ms\":" + firstByteDelayMs
                    + ",\"event_interval_ms\":" + eventIntervalMs
                    + ",\"stream_events\":" + streamEvents
                    + ",\"content_bytes\":" + contentBytes
                    + ",\"prompt_tokens\":" + promptTokens
                    + ",\"completion_tokens\":" + completionTokens
                    + ",\"omit_usage\":" + omitUsage
                    + ",\"heartbeat\":" + heartbeat
                    + ",\"error_with_usage\":" + errorWithUsage
                    + ",\"disconnect_mode\":\"" + disconnectMode + "\""
                    + ",\"disconnect_after_events\":" + disconnectAfterEvents + "}";
        }

        private static int intIn(String value, int min, int max) {
            try {
                int parsed = Integer.parseInt(value);
                if (parsed < min || parsed > max) {
                    throw new IllegalArgumentException("out of range");
                }
                return parsed;
            } catch (NumberFormatException invalid) {
                throw new IllegalArgumentException("invalid integer");
            }
        }

        private static long longIn(String value, long min, long max) {
            try {
                long parsed = Long.parseLong(value);
                if (parsed < min || parsed > max) {
                    throw new IllegalArgumentException("out of range");
                }
                return parsed;
            } catch (NumberFormatException invalid) {
                throw new IllegalArgumentException("invalid integer");
            }
        }

        private static boolean bool(String value) {
            if ("true".equals(value)) {
                return true;
            }
            if ("false".equals(value)) {
                return false;
            }
            throw new IllegalArgumentException("invalid boolean");
        }
    }
}
