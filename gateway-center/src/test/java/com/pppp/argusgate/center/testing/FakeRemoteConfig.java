package com.pppp.argusgate.center.testing;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Objects;

import com.pppp.argusgate.center.publication.RemoteConfig;
import com.pppp.argusgate.center.publication.RemoteConfigException;
import com.pppp.argusgate.center.publication.RemoteConfigPort;

/**
 * Deterministic fake remote target. Reads can be scripted in order, including failures; writes
 * update the value the next unscripted read returns.
 */
public final class FakeRemoteConfig implements RemoteConfigPort {

    private record ReadStep(RemoteConfig value, RemoteConfigException failure) {
    }

    private final Deque<ReadStep> reads = new ArrayDeque<>();
    private final Deque<RemoteConfigException> writeFailures = new ArrayDeque<>();
    private final List<String> created = new ArrayList<>();
    private final List<String> casAttempts = new ArrayList<>();
    private final List<String> casBaseMd5s = new ArrayList<>();
    private String content;
    private boolean closed;

    public synchronized void setContent(String next) {
        content = next;
    }

    public synchronized String content() {
        return content;
    }

    public synchronized void enqueueRead(String next) {
        reads.add(new ReadStep(RemoteConfig.of(next), null));
    }

    public synchronized void enqueueReadFailure(RemoteConfigException exception) {
        reads.add(new ReadStep(null, exception));
    }

    public synchronized void enqueueWriteFailure(RemoteConfigException exception) {
        writeFailures.add(exception);
    }

    public synchronized List<String> created() {
        return List.copyOf(created);
    }

    public synchronized List<String> casAttempts() {
        return List.copyOf(casAttempts);
    }

    public synchronized List<String> casBaseMd5s() {
        return List.copyOf(casBaseMd5s);
    }

    public synchronized int writes() {
        return created.size() + casAttempts.size();
    }

    @Override
    public synchronized RemoteConfig read() throws RemoteConfigException {
        if (closed) {
            throw new RemoteConfigException(false);
        }
        ReadStep step = reads.poll();
        if (step != null) {
            if (step.failure() != null) {
                throw step.failure();
            }
            return step.value();
        }
        return RemoteConfig.of(content);
    }

    @Override
    public synchronized void create(String next) throws RemoteConfigException {
        if (!writeFailures.isEmpty()) {
            throw writeFailures.poll();
        }
        created.add(next);
        content = next;
    }

    @Override
    public synchronized boolean cas(String next, String previousMd5) throws RemoteConfigException {
        if (!writeFailures.isEmpty()) {
            throw writeFailures.poll();
        }
        casAttempts.add(next);
        casBaseMd5s.add(previousMd5);
        if (!Objects.equals(previousMd5, RemoteConfig.md5(content))) {
            return false;
        }
        content = next;
        return true;
    }

    @Override
    public synchronized void close() {
        closed = true;
    }

    /** Clears all scripted and recorded state between tests. */
    public synchronized void reset() {
        reads.clear();
        writeFailures.clear();
        created.clear();
        casAttempts.clear();
        casBaseMd5s.clear();
        content = null;
    }

    public static RemoteConfigException retryableFailure() {
        return new RemoteConfigException(true);
    }

    public static RemoteConfigException deterministicFailure() {
        return new RemoteConfigException(false);
    }
}
