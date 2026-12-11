package com.pppp.argusgate.center.publication.nacos;

import java.time.Duration;

import com.alibaba.nacos.api.config.ConfigService;
import com.alibaba.nacos.api.config.listener.AbstractListener;
import com.alibaba.nacos.api.config.listener.Listener;
import com.alibaba.nacos.api.exception.NacosException;
import com.pppp.argusgate.center.publication.RemoteConfig;
import com.pppp.argusgate.center.publication.RemoteConfigException;
import com.pppp.argusgate.center.publication.RemoteConfigPort;

/**
 * Nacos adapter. Reads use {@code getConfigAndSignListener}, which queries the server directly;
 * the temporary listener is removed immediately and never invoked. This avoids the local
 * failover/snapshot fallback of plain {@code getConfig} being mistaken for server confirmation.
 */
public final class NacosRemoteConfigPort implements RemoteConfigPort {

    private final ConfigService client;
    private final String dataId;
    private final String group;
    private final long timeoutMillis;
    private volatile boolean closed;

    public NacosRemoteConfigPort(ConfigService client, String dataId, String group, Duration timeout) {
        this.client = client;
        this.dataId = dataId;
        this.group = group;
        this.timeoutMillis = timeout.toMillis();
    }

    @Override
    public RemoteConfig read() throws RemoteConfigException {
        if (closed) {
            throw new RemoteConfigException(false);
        }
        Listener listener = new AbstractListener() {
            @Override
            public void receiveConfigInfo(String content) {
                // Removed before any long-poll notification can be delivered.
            }
        };
        try {
            return RemoteConfig.of(client.getConfigAndSignListener(dataId, group, timeoutMillis, listener));
        } catch (NacosException exception) {
            throw new RemoteConfigException(retryable(exception.getErrCode()));
        } finally {
            try {
                client.removeListener(dataId, group, listener);
            } catch (RuntimeException ignored) {
                // The read already used a direct server query; a failed listener cleanup is harmless.
            }
        }
    }

    @Override
    public void create(String content) throws RemoteConfigException {
        if (closed) {
            throw new RemoteConfigException(false);
        }
        try {
            if (!client.publishConfig(dataId, group, content)) {
                throw new RemoteConfigException(true);
            }
        } catch (NacosException exception) {
            throw new RemoteConfigException(retryable(exception.getErrCode()));
        }
    }

    @Override
    public boolean cas(String content, String previousMd5) throws RemoteConfigException {
        if (closed) {
            throw new RemoteConfigException(false);
        }
        try {
            return client.publishConfigCas(dataId, group, content, previousMd5);
        } catch (NacosException exception) {
            throw new RemoteConfigException(retryable(exception.getErrCode()));
        }
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        try {
            client.shutDown();
        } catch (NacosException ignored) {
            // Shutdown is best effort; no credentials or addresses are logged.
        }
    }

    private static boolean retryable(int code) {
        return code == NacosException.CLIENT_DISCONNECT || code == NacosException.CLIENT_OVER_THRESHOLD
                || code == NacosException.CLIENT_ERROR || code == NacosException.SERVER_ERROR
                || code == NacosException.BAD_GATEWAY || code == NacosException.OVER_THRESHOLD;
    }
}
