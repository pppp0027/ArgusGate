package com.pppp.argusgate.demo.dubbo;

import com.pppp.argusgate.sdk.annotation.ArgusGateProtocol;
import com.pppp.argusgate.sdk.annotation.ArgusGateService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** Supplies deterministic demo results and explicit failure/delay probes. */
@ArgusGateService(service = "${argusgate.demo.dubbo.service-name:demo-dubbo-provider}",
        protocol = ArgusGateProtocol.DUBBO, port = "${argusgate.demo.dubbo.port:20880}",
        version = "${DEMO_SERVICE_VERSION:v1}")
@Component
@ConditionalOnProperty(prefix = "argusgate.demo.dubbo", name = "enabled", havingValue = "true")
public final class DemoEchoServiceImpl implements DemoEchoService {

    @Override
    public String echo(String value) {
        return "echo:" + value;
    }

    @Override
    public int add(int left, int right) {
        return left + right;
    }

    @Override
    public void fail() {
        throw new IllegalStateException("Demo business failure");
    }

    @Override
    public long delay(long milliseconds) {
        try {
            Thread.sleep(milliseconds);
            return milliseconds;
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Demo delay interrupted");
        }
    }
}
