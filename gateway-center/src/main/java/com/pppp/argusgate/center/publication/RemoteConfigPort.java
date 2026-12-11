package com.pppp.argusgate.center.publication;

/**
 * Server-facing configuration distribution port. Reads must return the server's current value or
 * fail explicitly; local failover, snapshot or cache fallback content is not a valid confirmation.
 */
public interface RemoteConfigPort extends AutoCloseable {

    RemoteConfig read() throws RemoteConfigException;

    /** Creates a configuration that the server reported as absent. */
    void create(String content) throws RemoteConfigException;

    /**
     * Overwrites an existing configuration only when its current MD5 equals the given baseline.
     *
     * @return true when the server accepted the conditional write
     */
    boolean cas(String content, String previousMd5) throws RemoteConfigException;

    @Override
    void close();
}
