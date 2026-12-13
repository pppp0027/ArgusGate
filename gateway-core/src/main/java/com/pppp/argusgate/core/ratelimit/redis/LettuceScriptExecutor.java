package com.pppp.argusgate.core.ratelimit.redis;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import com.pppp.argusgate.core.dependency.Dependency;
import com.pppp.argusgate.core.dependency.DependencyState;
import com.pppp.argusgate.core.dependency.DependencyStateRegistry;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.ConnectionFuture;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisFuture;
import io.lettuce.core.RedisURI;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.SocketOptions;
import io.lettuce.core.TimeoutOptions;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.async.RedisAsyncCommands;
import io.lettuce.core.codec.StringCodec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Lettuce async adapter; the only class that knows Redis connection and command types. */
public final class LettuceScriptExecutor implements RedisScriptExecutor {

    private static final Logger LOG = LoggerFactory.getLogger(LettuceScriptExecutor.class);

    private final RedisRateLimitSettings settings;
    private final Clock clock;
    private final DependencyStateRegistry dependencies;
    private RedisClient client;
    private StatefulRedisConnection<String, String> connection;
    private RedisAsyncCommands<String, String> commands;
    private volatile boolean closed;
    private volatile boolean connected;
    private volatile Instant lastSuccess;

    public LettuceScriptExecutor(RedisRateLimitSettings settings, Clock clock,
                                 DependencyStateRegistry dependencies) {
        this.settings = settings;
        this.clock = clock;
        this.dependencies = dependencies;
    }

    @Override
    public synchronized void start() {
        if (closed) {
            throw new IllegalStateException("Redis rate limit client is closed");
        }
        if (commands != null) {
            return;
        }
        RedisClient created = null;
        ConnectionFuture<StatefulRedisConnection<String, String>> future = null;
        try {
            RedisURI uri = redisUri();
            created = RedisClient.create(uri);
            created.setOptions(ClientOptions.builder()
                    .autoReconnect(true)
                    .socketOptions(SocketOptions.builder()
                            .connectTimeout(settings.connectTimeout())
                            .build())
                    .timeoutOptions(TimeoutOptions.builder()
                            .timeoutCommands()
                            .fixedTimeout(settings.commandTimeout())
                            .build())
                    .build());
            future = created.connectAsync(StringCodec.UTF8, uri);
            StatefulRedisConnection<String, String> established = future.toCompletableFuture()
                    .get(settings.connectTimeout().toMillis(), TimeUnit.MILLISECONDS);
            client = created;
            connection = established;
            commands = established.async();
            connected = true;
            lastSuccess = Instant.now(clock);
            dependencies.update(Dependency.REDIS, DependencyState.UP, lastSuccess);
        } catch (Exception exception) {
            if (future != null) {
                future.cancel(true);
            }
            if (created != null) {
                try {
                    created.shutdown(Duration.ZERO, Duration.ofSeconds(2));
                } catch (RuntimeException ignored) {
                    // Startup failure is reported below without connection details.
                }
            }
            throw new IllegalStateException("Redis rate limit connection failed (" + describe(exception) + ")");
        }
    }

    private RedisURI redisUri() {
        RedisURI.Builder builder = RedisURI.builder()
                .withHost(settings.host())
                .withPort(settings.port())
                .withDatabase(settings.database())
                .withSsl(settings.ssl())
                .withTimeout(settings.commandTimeout());
        if (!settings.password().isEmpty()) {
            if (settings.username().isEmpty()) {
                builder.withPassword(settings.password());
            } else {
                builder.withAuthentication(settings.username(), settings.password());
            }
        }
        return builder.build();
    }

    @Override
    public CompletableFuture<String> loadScript(String script) {
        RedisAsyncCommands<String, String> active = commands;
        if (closed || active == null) {
            return CompletableFuture.failedFuture(new IllegalStateException("Redis rate limit client is not running"));
        }
        try {
            return observe(active.scriptLoad(script));
        } catch (RuntimeException exception) {
            markFailure();
            return CompletableFuture.failedFuture(exception);
        }
    }

    @Override
    public CompletableFuture<Object> evalSha(String digest, String key, List<String> arguments) {
        RedisAsyncCommands<String, String> active = commands;
        if (closed || active == null) {
            return CompletableFuture.failedFuture(new IllegalStateException("Redis rate limit client is not running"));
        }
        try {
            RedisFuture<Object> future = active.<Object>evalsha(digest, ScriptOutputType.MULTI,
                    new String[]{key}, arguments.toArray(String[]::new));
            return observe(future);
        } catch (RuntimeException exception) {
            markFailure();
            return CompletableFuture.failedFuture(exception);
        }
    }

    @Override
    public CompletableFuture<Object> eval(String script, List<String> keys, List<String> arguments) {
        RedisAsyncCommands<String, String> active = commands;
        if (closed || active == null) {
            return CompletableFuture.failedFuture(new IllegalStateException("Redis client is not running"));
        }
        try {
            return observe(active.<Object>eval(script, ScriptOutputType.MULTI,
                    keys.toArray(String[]::new), arguments.toArray(String[]::new)));
        } catch (RuntimeException exception) {
            markFailure();
            return CompletableFuture.failedFuture(exception);
        }
    }

    private <T> CompletableFuture<T> observe(RedisFuture<T> future) {
        CompletableFuture<T> result = new CompletableFuture<>();
        future.whenComplete((value, error) -> {
            if (error == null) {
                markSuccess();
                result.complete(value);
            } else {
                if (!isCancellation(error)) {
                    markFailure();
                }
                result.completeExceptionally(error);
            }
        });
        result.whenComplete((value, error) -> {
            if (result.isCancelled()) {
                future.cancel(true);
            }
        });
        return result;
    }

    private void markSuccess() {
        lastSuccess = Instant.now(clock);
        if (!connected) {
            connected = true;
            LOG.info("redis rate limit connection=UP lastSuccessfulCheck={}", lastSuccess);
        }
        dependencies.update(Dependency.REDIS, DependencyState.UP, lastSuccess);
    }

    private void markFailure() {
        if (connected) {
            connected = false;
            LOG.warn("redis rate limit connection=DOWN lastSuccessfulCheck={}",
                    lastSuccess == null ? "-" : lastSuccess);
        }
        dependencies.update(Dependency.REDIS, DependencyState.DEGRADED, lastSuccess);
    }

    private static boolean isCancellation(Throwable error) {
        Throwable cause = unwrap(error);
        return cause instanceof CancellationException;
    }

    private static String describe(Throwable error) {
        Throwable cause = unwrap(error);
        return cause == null ? "unknown" : cause.getClass().getSimpleName();
    }

    private static Throwable unwrap(Throwable error) {
        Throwable cause = error;
        while ((cause instanceof CompletionException || cause instanceof ExecutionException)
                && cause.getCause() != null) {
            cause = cause.getCause();
        }
        return cause;
    }

    @Override
    public boolean isClosed() {
        return closed;
    }

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        StatefulRedisConnection<String, String> activeConnection = connection;
        connection = null;
        commands = null;
        if (activeConnection != null) {
            try {
                activeConnection.close();
            } catch (RuntimeException ignored) {
                // Closing is best effort; the client shutdown below still releases resources.
            }
        }
        RedisClient activeClient = client;
        client = null;
        if (activeClient != null) {
            try {
                activeClient.shutdown(Duration.ZERO, Duration.ofSeconds(2));
            } catch (RuntimeException ignored) {
                // Nothing else can be done during shutdown.
            }
        }
        connected = false;
        dependencies.update(Dependency.REDIS, DependencyState.DOWN, lastSuccess);
    }
}
