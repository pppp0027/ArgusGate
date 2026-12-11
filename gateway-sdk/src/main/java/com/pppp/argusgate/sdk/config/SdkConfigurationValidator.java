package com.pppp.argusgate.sdk.config;

import java.net.URI;

/** Validates enabled SDK configuration without exposing input values or parser exceptions. */
public final class SdkConfigurationValidator {
    public void validate(ArgusGateSdkProperties properties) {
        if (properties == null) {
            throw RegistrationRules.invalid("configuration", "is required");
        }
        if (!properties.isEnabled()) {
            return;
        }
        ArgusGateSdkProperties.Nacos nacos = properties.getNacos();
        if (nacos == null) {
            throw RegistrationRules.invalid("nacos", "is required when enabled");
        }
        validateServerAddresses(nacos.getServerAddr());
        requireText(nacos.getNamespace(), "nacos.namespace");
        requireText(nacos.getUsername(), "nacos.username");
        requireText(nacos.getPassword(), "nacos.password");
        RegistrationRules.validate(properties.getRegistration());
    }

    private void validateServerAddresses(String addresses) {
        requireText(addresses, "nacos.server-addr");
        if (addresses.codePoints().anyMatch(character -> Character.isWhitespace(character)
                || Character.isSpaceChar(character) || Character.isISOControl(character))) {
            throw invalidAddress();
        }
        for (String address : addresses.split(",", -1)) {
            try {
                URI uri = new URI("http://" + address);
                if (uri.getHost() == null || uri.getPort() < 1 || uri.getPort() > 65535
                        || uri.getRawUserInfo() != null || uri.getRawQuery() != null
                        || uri.getRawFragment() != null || !uri.getRawPath().isEmpty()) {
                    throw invalidAddress();
                }
            } catch (java.net.URISyntaxException | IllegalArgumentException ignored) {
                throw invalidAddress();
            }
        }
    }

    private void requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw RegistrationRules.invalid(field, "is required when enabled");
        }
    }

    private IllegalArgumentException invalidAddress() {
        return RegistrationRules.invalid("nacos.server-addr", "must contain comma-separated host:port addresses only");
    }
}
