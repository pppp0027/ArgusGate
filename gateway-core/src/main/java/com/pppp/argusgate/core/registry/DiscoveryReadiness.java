package com.pppp.argusgate.core.registry;

/** Readiness view of the discovery control thread; it does not perform network I/O. */
public interface DiscoveryReadiness {

    /** True when every currently desired service has completed a first sync attempt. */
    boolean initialSyncAttempted();
}
