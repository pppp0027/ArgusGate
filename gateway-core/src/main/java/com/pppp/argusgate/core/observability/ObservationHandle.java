package com.pppp.argusgate.core.observability;

/**
 * Registration handle for observer/listener subscriptions. Closing a handle removes only the
 * registration created by that call and never affects a later registration. Implementations are
 * idempotent and must not throw from {@link #close()}.
 */
@FunctionalInterface
public interface ObservationHandle extends AutoCloseable {

    @Override
    void close();
}
