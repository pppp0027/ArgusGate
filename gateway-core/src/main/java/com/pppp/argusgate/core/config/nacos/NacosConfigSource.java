package com.pppp.argusgate.core.config.nacos;

import java.time.Clock;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;

import com.pppp.argusgate.core.config.GatewayConfigCapabilities;
import com.pppp.argusgate.core.config.GatewayConfigJsonParser;
import com.pppp.argusgate.core.config.GatewayConfigOrigin;
import com.pppp.argusgate.core.config.GatewayConfigStore;
import com.pppp.argusgate.core.config.GatewayConfigUpdater;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Startup establishes version one before buffered listener notifications can publish. */
public final class NacosConfigSource implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(NacosConfigSource.class);
    private final NacosConfigClient client;
    private final GatewayConfigJsonParser parser;
    private final AtomicReference<String> pending = new AtomicReference<>();
    private GatewayConfigStore store;
    private GatewayConfigUpdater updater;
    private String initialContent;
    private boolean bootstrapping;
    private boolean closed;
    private Boolean connected;

    public NacosConfigSource(NacosConfigClient client, GatewayConfigJsonParser parser) {
        this.client = client;
        this.parser = parser;
    }

    public GatewayConfigStore bootstrap(Clock clock) {
        return bootstrap(clock, false);
    }

    public GatewayConfigStore bootstrap(Clock clock, boolean rateLimitEnabled) {
        return bootstrap(clock, rateLimitEnabled, false);
    }

    public GatewayConfigStore bootstrap(Clock clock, boolean rateLimitEnabled, boolean dubboEnabled) {
        return bootstrap(clock, new GatewayConfigCapabilities(true, rateLimitEnabled, dubboEnabled));
    }

    public GatewayConfigStore bootstrap(Clock clock, GatewayConfigCapabilities capabilities) {
        synchronized (this) {
            if (closed || bootstrapping) { throw new IllegalStateException("Nacos configuration bootstrap already attempted"); }
            bootstrapping = true;
        }
        try {
            String content = client.readAndListen(this::receive);
            var candidate = parser.parse(content);
            GatewayConfigStore loaded = new GatewayConfigStore(candidate, clock,
                    capabilities,
                    GatewayConfigOrigin.nacos(content));
            synchronized (this) {
                if (closed) { throw new IllegalStateException("Nacos configuration source closed during bootstrap"); }
                initialContent = content;
                store = loaded;
                connected = Boolean.TRUE;
            }
            return loaded;
        } catch (IllegalArgumentException exception) {
            close();
            throw exception;
        } catch (RuntimeException exception) {
            close();
            throw new IllegalStateException("Nacos initial configuration load failed");
        }
    }

    private synchronized void receive(String content) {
        if (closed) { return; }
        String input = content == null ? "" : content;
        if (updater == null) { pending.set(input); }
        else { updater.offer(input); }
    }

    public synchronized void activate() {
        if (closed || store == null) { throw new IllegalStateException("Nacos configuration source is not initialized"); }
        if (updater != null) { return; }
        updater = new GatewayConfigUpdater(store, parser, initialContent);
        initialContent = null;
        String content = pending.getAndSet(null);
        if (content != null) { updater.offer(content); }
    }

    public void checkConnection() {
        boolean current;
        try { current = client.connected(); }
        catch (RuntimeException exception) { current = false; }
        synchronized (this) {
            if (closed || Boolean.valueOf(current).equals(connected)) { return; }
            connected = current;
            LOG.info("nacos config connection={} lastSuccessfulSync={}", current ? "UP" : "DOWN",
                    store == null ? "-" : store.current().loadedAt());
        }
    }

    /** Last observed connection state; null means the status monitor has not run yet. */
    public synchronized Boolean connected() {
        return connected;
    }

    /** Time of the last successfully loaded configuration; used only in health details. */
    public synchronized Instant lastSuccessfulSync() {
        return store == null ? null : store.current().loadedAt();
    }

    @Override
    public void close() {
        GatewayConfigUpdater active;
        synchronized (this) {
            if (closed) { return; }
            closed = true;
            pending.set(null);
            active = updater;
        }
        if (active != null) { active.close(); }
        client.close();
    }
}
