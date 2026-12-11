package com.pppp.argusgate.sdk.registration;

import java.util.List;

/** Infrastructure seam for one service/group batch; implementations isolate per-endpoint cleanup failures. */
public interface RegistrationClient extends AutoCloseable {
    void register(List<ServiceEndpoint> endpoints) throws Exception;

    void deregister(List<ServiceEndpoint> endpoints) throws Exception;

    @Override
    void close() throws Exception;
}
