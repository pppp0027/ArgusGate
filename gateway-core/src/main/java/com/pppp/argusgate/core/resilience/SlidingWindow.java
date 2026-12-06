package com.pppp.argusgate.core.resilience;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Count-based sliding window of logical request outcomes. It stores only booleans and is owned by
 * the circuit breaker's short synchronized sections.
 */
public final class SlidingWindow {

    private final Deque<Boolean> results = new ArrayDeque<>();
    private int capacity;
    private int successes;
    private int failures;

    public SlidingWindow(int capacity) {
        if (capacity < 1) {
            throw new IllegalArgumentException("sliding window capacity must be positive");
        }
        this.capacity = capacity;
    }

    public void resize(int newCapacity) {
        if (newCapacity < 1) {
            throw new IllegalArgumentException("sliding window capacity must be positive");
        }
        if (newCapacity == capacity) {
            return;
        }
        capacity = newCapacity;
        while (results.size() > capacity) {
            removeOldest();
        }
    }

    public void record(boolean success) {
        if (results.size() == capacity) {
            removeOldest();
        }
        results.addLast(success);
        if (success) {
            successes++;
        } else {
            failures++;
        }
    }

    public boolean shouldOpen(int minimumCalls, int failureRateThreshold) {
        if (minimumCalls < 1 || failureRateThreshold < 1 || failureRateThreshold > 100
                || results.size() < minimumCalls) {
            return false;
        }
        return (long) failures * 100 >= (long) failureRateThreshold * results.size();
    }

    public void clear() {
        results.clear();
        successes = 0;
        failures = 0;
    }

    private void removeOldest() {
        Boolean oldest = results.pollFirst();
        if (oldest == null) {
            return;
        }
        if (oldest) {
            successes--;
        } else {
            failures--;
        }
    }

    public int size() {
        return results.size();
    }

    public int successes() {
        return successes;
    }

    public int failures() {
        return failures;
    }

    public int capacity() {
        return capacity;
    }
}
