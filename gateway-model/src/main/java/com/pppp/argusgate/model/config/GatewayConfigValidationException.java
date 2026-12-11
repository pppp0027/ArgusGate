package com.pppp.argusgate.model.config;

/**
 * A whole-configuration rule failure. The message follows the gateway log format; the field
 * is a safe JSON path suitable for an administrative API response.
 */
public final class GatewayConfigValidationException extends IllegalArgumentException {

    private final String field;

    public GatewayConfigValidationException(String field, String message) {
        super(message);
        this.field = field;
    }

    public String field() {
        return field;
    }
}
