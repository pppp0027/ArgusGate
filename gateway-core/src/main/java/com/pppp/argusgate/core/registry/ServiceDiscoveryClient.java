package com.pppp.argusgate.core.registry;

import java.util.List;
import java.util.function.Consumer;

/** Discovery boundary: SDK callbacks, exceptions and credentials stay inside the adapter. */
public interface ServiceDiscoveryClient extends AutoCloseable {
    void subscribe(String service, Consumer<List<UpstreamInstance>> listener);
    void unsubscribe(String service, Consumer<List<UpstreamInstance>> listener);
    List<UpstreamInstance> instances(String service);
    boolean connected();
    @Override
    void close();
}
