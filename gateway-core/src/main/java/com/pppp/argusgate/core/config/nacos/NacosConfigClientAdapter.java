package com.pppp.argusgate.core.config.nacos;

import java.time.Duration;
import java.util.concurrent.Executor;
import java.util.function.Consumer;

import com.alibaba.nacos.api.config.ConfigService;
import com.alibaba.nacos.api.config.listener.Listener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class NacosConfigClientAdapter implements NacosConfigClient {
    private static final Logger LOG = LoggerFactory.getLogger(NacosConfigClientAdapter.class);
    private final ConfigService client;
    private final String dataId;
    private final String group;
    private final long timeoutMillis;
    private Listener listener;
    private boolean closed;

    public NacosConfigClientAdapter(ConfigService client, String dataId, String group, Duration timeout) {
        this.client = client;
        this.dataId = dataId;
        this.group = group;
        this.timeoutMillis = timeout.toMillis();
    }

    @Override
    public synchronized String readAndListen(Consumer<String> receiver) {
        if (closed || listener != null) {
            throw new IllegalStateException("Nacos configuration listener is unavailable or already registered");
        }
        listener = new Listener() {
            @Override public Executor getExecutor() { return null; }
            @Override public void receiveConfigInfo(String content) { receiver.accept(content); }
        };
        try {
            // Unlike getConfig, 3.3.0 queries the server directly and seeds the listener's MD5 baseline.
            return client.getConfigAndSignListener(dataId, group, timeoutMillis, listener);
        } catch (Exception exception) {
            close();
            throw new IllegalStateException("Nacos initial remote configuration query failed");
        }
    }

    @Override
    public synchronized boolean connected() {
        return !closed && "UP".equals(client.getServerStatus());
    }

    @Override
    public synchronized void close() {
        if (closed) { return; }
        closed = true;
        if (listener != null) {
            try { client.removeListener(dataId, group, listener); }
            catch (RuntimeException exception) { LOG.warn("Nacos configuration listener removal failed"); }
        }
        try { client.shutDown(); }
        catch (Exception exception) { LOG.warn("Nacos configuration client shutdown failed"); }
    }
}
