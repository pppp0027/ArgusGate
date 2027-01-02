package com.pppp.argusgate.core.llm.transport;

import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.Consumer;

/** Fixed-provider HTTP client pool. The caller owns timers and the logical request deadline. */
public final class ProviderClient implements AutoCloseable {

    public static final int MAX_RESPONSE_BYTES = 4 * 1024 * 1024;

    private final ScheduledExecutorService timers;
    private final Map<Duration, HttpClient> clients = new ConcurrentHashMap<>();
    private final Set<ProviderExchange> active = ConcurrentHashMap.newKeySet();
    private volatile boolean closed;

    public ProviderClient(ScheduledExecutorService timers) {
        this.timers = timers;
    }

    public CompletableFuture<ProviderReply> send(URI endpoint, String apiKey, Duration connectTimeout,
                                                 Duration firstByteTimeout, Duration idleTimeout,
                                                 byte[] body, boolean stream, Consumer<String> event,
                                                 Runnable firstByte) {
        return send(endpoint, apiKey, connectTimeout, firstByteTimeout, idleTimeout, body, stream,
                event, firstByte, null, MAX_RESPONSE_BYTES, SseFrameTransform.IDENTITY);
    }

    public CompletableFuture<ProviderReply> send(URI endpoint, String apiKey, Duration connectTimeout,
                                                 Duration firstByteTimeout, Duration idleTimeout,
                                                 byte[] body, boolean stream, Consumer<String> event,
                                                 Runnable firstByte, String traceId, int maxResponseBytes,
                                                 SseFrameTransform frameTransform) {
        if (closed) {
            return CompletableFuture.failedFuture(new TransportFailure(TransportFailure.Kind.ABORTED));
        }
        int limit = maxResponseBytes > 0 ? maxResponseBytes : MAX_RESPONSE_BYTES;
        SseFrameTransform transform = frameTransform == null ? SseFrameTransform.IDENTITY : frameTransform;
        ProviderExchange exchange = new ProviderExchange(timers, idleTimeout, stream, limit, transform,
                active::remove, event, firstByte);
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(endpoint)
                    .header("Content-Type", "application/json")
                    .header("Accept", stream ? "text/event-stream" : "application/json")
                    .header("Authorization", "Bearer " + apiKey);
            if (traceId != null && !traceId.isEmpty()) {
                builder.header("X-Trace-Id", traceId);
            }
            HttpRequest request = builder.POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
            // Connect timeout is a client setting in JDK 17. The startup registry fixes its values.
            HttpClient client = clients.computeIfAbsent(connectTimeout, timeout -> HttpClient.newBuilder()
                    .version(HttpClient.Version.HTTP_1_1)
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .proxy(ProxySelector.of(null))
                    .connectTimeout(timeout).build());
            active.add(exchange);
            if (closed) {
                clients.clear();
                exchange.shutdown();
            } else {
                exchange.start(client, request, firstByteTimeout);
            }
        } catch (RuntimeException invalidRequest) {
            // JDK header validation exceptions can contain the entire Authorization value.
            exchange.shutdown();
        }
        return exchange;
    }

    @Override
    public void close() {
        closed = true;
        active.forEach(ProviderExchange::shutdown);
        clients.clear();
    }
}
