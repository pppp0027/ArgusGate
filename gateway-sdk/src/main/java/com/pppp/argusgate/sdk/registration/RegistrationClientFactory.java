package com.pppp.argusgate.sdk.registration;

/** Internal infrastructure/testing seam; applications normally use the supplied Nacos implementation. */
@FunctionalInterface
public interface RegistrationClientFactory {
    RegistrationClient create() throws Exception;
}
