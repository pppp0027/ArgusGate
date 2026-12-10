package com.pppp.argusgate.demo.dubbo;

/** Demo-only contract; the gateway calls it by configured name without this interface JAR. */
public interface DemoEchoService {

    String echo(String value);

    int add(int left, int right);

    void fail();

    long delay(long milliseconds);
}
