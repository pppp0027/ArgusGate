package com.pppp.argusgate.demo.dubbo;

/** Supplies deterministic demo results and explicit failure/delay probes. */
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
