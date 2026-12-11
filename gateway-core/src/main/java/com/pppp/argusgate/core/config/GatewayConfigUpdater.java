package com.pppp.argusgate.core.config;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

import com.pppp.argusgate.model.config.GatewayConfigCandidate;
import com.pppp.argusgate.model.config.GatewayConfigJsonCodec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Bounded, serial Nacos content publisher. Notifications only replace a latest-value mailbox;
 * deduplication happens in publication order so a final effective value can replace pending work.
 */
public final class GatewayConfigUpdater implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(GatewayConfigUpdater.class);
    private final Object gate = new Object();
    private final GatewayConfigStore store;
    private final GatewayConfigJsonCodec parser;
    private final ExecutorService executor;
    private final boolean ownsExecutor;
    private String pending;
    private String lastProcessedDigest;
    private String effectiveDigest;
    private boolean draining;
    private boolean closed;

    public GatewayConfigUpdater(GatewayConfigStore store, GatewayConfigJsonCodec parser, String initialContent) {
        this(store, parser, initialContent, Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task, "argusgate-nacos-config");
            thread.setDaemon(true);
            return thread;
        }), true);
    }

    GatewayConfigUpdater(GatewayConfigStore store, GatewayConfigJsonCodec parser, String initialContent,
                         ExecutorService executor) {
        this(store, parser, initialContent, executor, false);
    }

    private GatewayConfigUpdater(GatewayConfigStore store, GatewayConfigJsonCodec parser, String initialContent,
                                 ExecutorService executor, boolean ownsExecutor) {
        this.store = store;
        this.parser = parser;
        this.executor = executor;
        this.ownsExecutor = ownsExecutor;
        String digest = GatewayConfigOrigin.digest(initialContent == null ? "" : initialContent);
        lastProcessedDigest = digest;
        effectiveDigest = digest;
    }

    public void offer(String content) {
        String input = content == null ? "" : content;
        synchronized (gate) {
            if (closed) {
                throw new IllegalStateException("config updater is closed");
            }
            pending = input;
            if (draining) {
                return;
            }
            draining = true;
            try {
                executor.execute(this::drain);
            } catch (RejectedExecutionException exception) {
                draining = false;
                throw new IllegalStateException("config updater is stopping");
            }
        }
    }

    private void drain() {
        try {
            while (true) {
                String content;
                synchronized (gate) {
                    if (closed) {
                        return;
                    }
                    content = pending;
                    pending = null;
                }
                if (content == null) {
                    return;
                }
                String digest = GatewayConfigOrigin.digest(content);
                synchronized (gate) {
                    if (digest.equals(lastProcessedDigest)) {
                        continue;
                    }
                }
                if (digest.equals(effectiveDigest)) {
                    synchronized (gate) {
                        if (closed) { return; }
                        lastProcessedDigest = digest;
                    }
                    continue;
                }
                GatewayConfigOrigin origin = GatewayConfigOrigin.nacos(content);
                GatewayConfigCandidate candidate;
                try {
                    candidate = parser.parse(content);
                } catch (IllegalArgumentException exception) {
                    synchronized (gate) {
                        if (closed) { return; }
                        lastProcessedDigest = digest;
                    }
                    store.reportRejectedUpdate("NACOS");
                    LOG.warn("config update failed currentVersion={} sourceRevision={} reason={}",
                            store.current().version(), digest.substring(0, 12), safeReason(exception));
                    continue;
                }
                synchronized (gate) {
                    if (closed) {
                        return;
                    }
                    try {
                        store.update(candidate, origin);
                        lastProcessedDigest = digest;
                        effectiveDigest = digest;
                    } catch (IllegalArgumentException exception) {
                        lastProcessedDigest = digest;
                        LOG.warn("config update failed currentVersion={} sourceRevision={} reason={}",
                                store.current().version(), digest.substring(0, 12), safeReason(exception));
                    } catch (RuntimeException exception) {
                        lastProcessedDigest = digest;
                        store.reportRejectedUpdate("NACOS");
                        LOG.warn("config update failed currentVersion={} sourceRevision={} reason=internal",
                                store.current().version(), digest.substring(0, 12));
                    }
                }
            }
        } finally {
            synchronized (gate) {
                draining = false;
                if (!closed && pending != null) {
                    draining = true;
                    try {
                        executor.execute(this::drain);
                    } catch (RejectedExecutionException exception) {
                        draining = false;
                    }
                }
            }
        }
    }

    private static String safeReason(IllegalArgumentException exception) {
        String message = exception.getMessage();
        if (message == null || message.length() > 256) {
            return "invalid configuration";
        }
        return message.replaceAll("[\\r\\n]", " ");
    }

    @Override
    public void close() {
        synchronized (gate) {
            if (closed) {
                return;
            }
            closed = true;
            pending = null;
        }
        executor.shutdownNow();
    }
}
