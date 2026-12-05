package com.pppp.argusgate.core.config.nacos;

import java.util.function.Consumer;

/** Isolates remote startup reads, SDK callback registration and client ownership. */
public interface NacosConfigClient extends AutoCloseable {
    String readAndListen(Consumer<String> listener);
    boolean connected();
    @Override
    void close();
}
