package com.pppp.argusgate.sdk.config;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Map;
import java.util.Set;

/** Pure registration constraints shared by configuration validation and endpoint compilation. */
public final class RegistrationRules {
    private static final Set<String> RESERVED_KEYS = Set.of(
            "scheme", "argusgate.sdk.version", "argusgate.service.version");

    private RegistrationRules() { }

    public static void validate(ArgusGateSdkProperties.Registration registration) {
        if (registration == null) {
            throw invalid("registration", "is required");
        }
        group(registration.getGroup());
        if (!ipLiteral(registration.getIp())) {
            throw invalid("registration.ip", "must be an IPv4 or IPv6 literal");
        }
        weight(registration.getWeight());
        metadata(registration.getMetadata());
    }

    public static void group(String group) {
        if (group == null || !group.matches("[A-Za-z0-9._-]{1,128}")) {
            throw invalid("registration.group", "must contain 1-128 safe characters");
        }
    }

    public static void weight(double weight) {
        if (!Double.isFinite(weight) || weight <= 0) {
            throw invalid("registration.weight", "must be finite and positive");
        }
    }

    public static void metadata(Map<String, String> metadata) {
        if (metadata == null || metadata.size() > 16) {
            throw invalid("registration.metadata", "must contain at most 16 user entries");
        }
        metadata.forEach(RegistrationRules::metadataEntry);
    }

    public static void metadataEntry(String key, String value) {
        if (key == null || !key.matches("[A-Za-z0-9._-]{1,64}") || RESERVED_KEYS.contains(key)) {
            throw invalid("registration.metadata", "keys must be safe, 1-64 characters and not reserved");
        }
        metadataValue(value, "registration.metadata");
    }

    public static void metadataValue(String value, String field) {
        if (value == null || value.isEmpty() || value.length() > 128
                || value.codePoints().anyMatch(character -> Character.isWhitespace(character)
                || Character.isSpaceChar(character) || Character.isISOControl(character))) {
            throw invalid(field, "values must contain 1-128 characters without whitespace or controls");
        }
    }

    public static IllegalArgumentException invalid(String field, String rule) {
        return new IllegalArgumentException("argusgate.sdk." + field + " " + rule);
    }

    private static boolean ipLiteral(String ip) {
        if (ip == null || ip.isEmpty()) {
            return false;
        }
        if (ip.indexOf(':') >= 0) {
            if (!ip.matches("[0-9A-Fa-f:.]+")) {
                return false;
            }
            try {
                // A colon and a literal-only alphabet prevent host name resolution.
                InetAddress.getByName(ip);
                return true;
            } catch (UnknownHostException ignored) {
                return false;
            }
        }
        String[] octets = ip.split("\\.", -1);
        if (octets.length != 4) {
            return false;
        }
        for (String octet : octets) {
            if (!octet.matches("0|[1-9][0-9]{0,2}") || Integer.parseInt(octet) > 255) {
                return false;
            }
        }
        return true;
    }
}
