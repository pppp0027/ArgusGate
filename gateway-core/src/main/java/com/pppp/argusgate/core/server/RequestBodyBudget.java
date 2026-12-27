package com.pppp.argusgate.core.server;

/** Shared by all connections of a listener. Reservations count logical body bytes. */
final class RequestBodyBudget {
    private long available;

    RequestBodyBudget(long capacity) {
        available = capacity;
    }

    synchronized boolean reserve(long bytes) {
        if (bytes > available) {
            return false;
        }
        available -= bytes;
        return true;
    }

    synchronized void release(long bytes) {
        available += bytes;
    }
}
