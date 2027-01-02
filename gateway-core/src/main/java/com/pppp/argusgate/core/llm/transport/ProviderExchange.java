package com.pppp.argusgate.core.llm.transport;

import java.io.ByteArrayOutputStream;
import java.net.ConnectException;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import javax.net.ssl.SSLHandshakeException;

import com.pppp.argusgate.core.llm.transport.TransportFailure.Kind;

/**
 * Owns one JDK HTTP exchange through body termination (not just headers). HTTP callbacks are
 * serialized by Flow. The monitor arbitrates timeout/cancel against progress and termination;
 * cancellation of I/O, subscriber signals and future completions run outside the monitor.
 */
final class ProviderExchange extends CompletableFuture<ProviderReply> implements Flow.Subscriber<List<ByteBuffer>> {

    // One HTTP/1.1 read may coalesce many small events. Never queue a second such batch.
    private static final int MAX_STREAM_BATCH_BYTES = 64 * 1024;
    private static final int MAX_ERROR_BYTES = 64 * 1024;

    private final ScheduledExecutorService timers;
    private final Duration idleTimeout;
    private final int maxResponseBytes;
    private final SseFrameTransform frameTransform;
    private final Consumer<ProviderExchange> release;
    private final ByteArrayOutputStream body = new ByteArrayOutputStream();
    private final SseEventDecoder decoder = new SseEventDecoder();
    private final CompletableFuture<Kind> failure = new CompletableFuture<>();
    private final ProviderEventStream events;
    private final Consumer<String> eventData;
    private final Runnable firstByte;
    private CompletableFuture<?> http;
    private Flow.Subscription upstream;
    private volatile int status;
    private boolean protocolError;
    private boolean startedBody;
    private long idleDeadline;
    private ScheduledFuture<?> timer;
    private volatile boolean stopped;

    ProviderExchange(ScheduledExecutorService timers, Duration idleTimeout, boolean stream,
                     int maxResponseBytes, SseFrameTransform frameTransform,
                     Consumer<ProviderExchange> release, Consumer<String> eventData, Runnable firstByte) {
        this.timers = timers;
        this.idleTimeout = idleTimeout;
        this.maxResponseBytes = maxResponseBytes;
        this.frameTransform = frameTransform;
        this.release = release;
        this.eventData = eventData;
        this.firstByte = firstByte;
        this.events = stream ? new ProviderEventStream(this::read, this::stop) : null;
    }

    void start(HttpClient client, HttpRequest request, Duration firstByteTimeout) {
        CompletableFuture<HttpResponse<Flow.Publisher<List<ByteBuffer>>>> response;
        synchronized (this) {
            if (stopped) {
                return;
            }
            timer = schedule(Kind.FIRST_BYTE_TIMEOUT, firstByteTimeout.toNanos());
            response = client.sendAsync(request, HttpResponse.BodyHandlers.ofPublisher());
            http = response;
        }
        response.whenComplete((reply, error) -> {
            if (error != null) {
                fail(connectionFailure(error) ? Kind.CONNECT : Kind.BEFORE_BODY);
                return;
            }
            status = reply.statusCode();
            if (success()) {
                List<String> types = reply.headers().allValues("Content-Type");
                protocolError = events != null
                        ? types.size() != 1 || !"text/event-stream".equalsIgnoreCase(types.get(0).split(";", 2)[0].trim())
                        : reply.headers().firstValueAsLong("Content-Length").orElse(0) > maxResponseBytes;
            }
            // Even a rejected/late response must be subscribed and cancelled to release the socket.
            reply.body().subscribe(this);
        });
    }

    private static boolean connectionFailure(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof ConnectException || cause instanceof HttpConnectTimeoutException
                    || cause instanceof UnknownHostException || cause instanceof SSLHandshakeException) {
                return true;
            }
        }
        return false;
    }

    private boolean success() {
        return status >= 200 && status < 300;
    }

    @Override
    public void onSubscribe(Flow.Subscription subscription) {
        synchronized (this) {
            if (!stopped) {
                upstream = subscription;
            }
        }
        if (stopped) {
            subscription.cancel();
        } else if (protocolError) {
            fail(Kind.PROTOCOL);
        } else {
            read();
        }
    }

    private void read() {
        if (!stopped) {
            upstream.request(1);
        }
    }

    @Override
    public void onNext(List<ByteBuffer> buffers) {
        if (stopped) {
            return;
        }
        try {
            if (!success()) {
                collectError(buffers);
            } else if (events == null) {
                collect(buffers);
            } else {
                decode(buffers);
            }
        } catch (TransportFailure invalid) {
            fail(invalid.kind());
        } catch (RuntimeException unavailable) {
            fail(Kind.ABORTED);
        }
    }

    private void collectError(List<ByteBuffer> buffers) {
        for (ByteBuffer buffer : buffers) {
            if (buffer.remaining() > MAX_ERROR_BYTES - body.size()) {
                if (stop()) {
                    complete(new ProviderReply(status, new byte[0]));
                }
                return;
            }
            byte[] bytes = new byte[buffer.remaining()];
            buffer.get(bytes);
            body.writeBytes(bytes);
        }
        read();
    }

    private void collect(List<ByteBuffer> buffers) {
        for (ByteBuffer buffer : buffers) {
            if (buffer.remaining() > maxResponseBytes - body.size()) {
                throw new TransportFailure(Kind.PROTOCOL);
            }
            if (buffer.hasRemaining()) {
                if (!startedBody) {
                    firstByte.run();
                }
                progress();
                byte[] bytes = new byte[buffer.remaining()];
                buffer.get(bytes);
                body.writeBytes(bytes);
            }
        }
        read();
    }

    private void decode(List<ByteBuffer> buffers) {
        int remaining = MAX_STREAM_BATCH_BYTES;
        List<byte[]> batch = new ArrayList<>();
        for (ByteBuffer buffer : buffers) {
            if (buffer.remaining() > remaining) {
                throw new TransportFailure(Kind.PROTOCOL);
            }
            remaining -= buffer.remaining();
            if (startedBody && buffer.hasRemaining()) {
                progress();
            }
            while (buffer.hasRemaining() && !stopped) {
                byte[] event = decoder.next(buffer);
                if (event == null) {
                    break;
                }
                String payload = decoder.payload();
                byte[] outgoing = (frameTransform == SseFrameTransform.IDENTITY || decoder.done() || payload == null)
                        ? event : frameTransform.apply(event, payload);
                batch.add(outgoing);
                eventData.accept(payload);
                if (!startedBody) {
                    progress();
                    complete(new ProviderReply(status, new byte[0], events, events::cancel, failure));
                }
                if (decoder.done()) {
                    if (stop()) {
                        events.accept(batch, true);
                    }
                    return;
                }
            }
        }
        if (!startedBody) {
            read(); // A partial event must not reset the first-event clock.
        } else if (!stopped) {
            events.accept(batch, false);
        }
    }

    @Override
    public void onComplete() {
        if (events != null && success()) {
            fail(startedBody ? Kind.ABORTED : Kind.BEFORE_BODY); // No [DONE].
        } else if (stop()) {
            complete(new ProviderReply(status, body.toByteArray()));
        }
    }

    @Override
    public void onError(Throwable error) {
        fail(startedBody ? Kind.ABORTED : Kind.BEFORE_BODY);
    }

    private synchronized void progress() {
        if (stopped) {
            return;
        }
        idleDeadline = System.nanoTime() + idleTimeout.toNanos();
        if (!startedBody) {
            startedBody = true;
            timer.cancel(false);
            timer = schedule(Kind.IDLE_TIMEOUT, idleTimeout.toNanos());
        }
    }

    private ScheduledFuture<?> schedule(Kind kind, long delay) {
        return timers.schedule(() -> timeout(kind), delay, TimeUnit.NANOSECONDS);
    }

    private void timeout(Kind kind) {
        synchronized (this) {
            if (stopped || (kind == Kind.FIRST_BYTE_TIMEOUT && startedBody)) {
                return;
            }
            long remaining = idleDeadline - System.nanoTime();
            if (kind == Kind.IDLE_TIMEOUT && remaining > 0) {
                // At most one idle task per exchange, even during high-frequency streaming.
                timer = schedule(kind, remaining);
                return;
            }
            stopped = true;
        }
        releaseHttp();
        signalFailure(kind);
    }

    void shutdown() {
        fail(Kind.ABORTED);
    }

    private void fail(Kind kind) {
        if (stop()) {
            signalFailure(kind);
        }
    }

    private void signalFailure(Kind kind) {
        if (status != 0 && !success() && kind != Kind.ABORTED) {
            complete(new ProviderReply(status, new byte[0]));
            return;
        }
        TransportFailure error = new TransportFailure(kind);
        if (!completeExceptionally(error) && events != null) {
            failure.complete(kind);
            events.fail(error);
        }
    }

    @Override
    public boolean cancel(boolean mayInterruptIfRunning) {
        if (events != null) {
            events.cancel();
        } else {
            stop();
        }
        return super.cancel(mayInterruptIfRunning);
    }

    private boolean stop() {
        synchronized (this) {
            if (stopped) {
                return false;
            }
            stopped = true;
            if (timer != null) {
                timer.cancel(false);
            }
        }
        releaseHttp();
        return true;
    }

    private void releaseHttp() {
        release.accept(this);
        if (upstream != null) {
            upstream.cancel();
        }
        if (http != null && !http.isDone()) {
            http.cancel(true);
        }
    }
}
