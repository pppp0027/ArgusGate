package com.pppp.argusgate.sdk.registration;

import com.pppp.argusgate.sdk.annotation.ArgusGateProtocol;
import com.pppp.argusgate.sdk.config.ArgusGateSdkProperties;
import com.pppp.argusgate.sdk.config.RegistrationRules;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Compiles declarations into validated, deduplicated effective registration endpoints. */
public final class EndpointCompiler {
    public List<ServiceEndpoint> compile(List<EndpointDefinition> definitions,
                                         ArgusGateSdkProperties properties, Integer actualHttpPort) {
        if (properties == null) {
            throw RegistrationRules.invalid("configuration", "is required");
        }
        RegistrationRules.validate(properties.getRegistration());
        if (definitions == null || definitions.isEmpty()) {
            throw RegistrationRules.invalid("endpoints", "must contain at least one declaration");
        }
        Map<InstanceIdentity, ServiceEndpoint> instances = new LinkedHashMap<>();
        for (EndpointDefinition definition : definitions) {
            ServiceEndpoint endpoint = compileOne(definition, properties.getRegistration(), actualHttpPort);
            InstanceIdentity identity = new InstanceIdentity(endpoint.service(), endpoint.group(), endpoint.ip(), endpoint.port());
            ServiceEndpoint previous = instances.putIfAbsent(identity, endpoint);
            if (previous != null && !previous.equals(endpoint)) {
                throw RegistrationRules.invalid("endpoints", "must not declare conflicting instance properties or protocols");
            }
        }
        return instances.values().stream()
                .sorted(Comparator.comparing(ServiceEndpoint::service)
                        .thenComparing(endpoint -> endpoint.protocol().name())
                        .thenComparing(ServiceEndpoint::group)
                        .thenComparingInt(ServiceEndpoint::port))
                .toList();
    }

    private ServiceEndpoint compileOne(EndpointDefinition definition,
                                       ArgusGateSdkProperties.Registration defaults, Integer actualHttpPort) {
        if (definition == null || definition.service() == null
                || !definition.service().matches("[A-Za-z0-9._-]+")) {
            throw RegistrationRules.invalid("annotation.service", "must contain safe service name characters");
        }
        if (definition.protocol() == null) {
            throw RegistrationRules.invalid("annotation.protocol", "is required");
        }
        String group = inherit(definition.group(), defaults.getGroup(), "annotation.group");
        RegistrationRules.group(group);
        double weight = defaults.getWeight();
        if (definition.weight() == null) {
            throw RegistrationRules.invalid("annotation.weight", "must be a finite positive number when supplied");
        }
        if (!definition.weight().isEmpty()) {
            try {
                if (!definition.weight().equals(definition.weight().strip())) {
                    throw new NumberFormatException();
                }
                weight = Double.parseDouble(definition.weight());
            } catch (NumberFormatException ignored) {
                throw RegistrationRules.invalid("annotation.weight", "must be a finite positive number when supplied");
            }
        }
        RegistrationRules.weight(weight);
        int port = effectivePort(definition, actualHttpPort);
        Map<String, String> annotationMetadata = annotationMetadata(definition.metadata());
        Map<String, String> metadata = new LinkedHashMap<>(defaults.getMetadata());
        metadata.putAll(annotationMetadata);
        RegistrationRules.metadata(metadata);
        metadata.put("scheme", definition.protocol().name().toLowerCase(Locale.ROOT));
        metadata.put("argusgate.sdk.version", "1");
        if (definition.version() == null) {
            throw RegistrationRules.invalid("annotation.version", "must be empty or a valid metadata value");
        }
        if (!definition.version().isEmpty()) {
            RegistrationRules.metadataValue(definition.version(), "annotation.version");
            metadata.put("argusgate.service.version", definition.version());
        }
        return new ServiceEndpoint(definition.service(), definition.protocol(), group,
                defaults.getIp(), port, weight, metadata);
    }

    private int effectivePort(EndpointDefinition definition, Integer actualHttpPort) {
        if (definition.port() == null) {
            throw RegistrationRules.invalid("annotation.port", "must be empty or an integer in 1-65535");
        }
        Integer declaredPort = definition.port().isEmpty() ? null : parsePort(definition.port());
        if (definition.protocol() == ArgusGateProtocol.DUBBO) {
            if (declaredPort == null) {
                throw RegistrationRules.invalid("annotation.port", "is required for Dubbo endpoints");
            }
            return declaredPort;
        }
        if (actualHttpPort == null || actualHttpPort < 1 || actualHttpPort > 65535) {
            throw RegistrationRules.invalid("annotation.port", "HTTP and HTTPS require an actual main Web Server port");
        }
        if (declaredPort != null && !declaredPort.equals(actualHttpPort)) {
            throw RegistrationRules.invalid("annotation.port", "must equal the actual main Web Server port");
        }
        return actualHttpPort;
    }

    private int parsePort(String value) {
        try {
            if (!value.matches("[0-9]+")) {
                throw new NumberFormatException();
            }
            int port = Integer.parseInt(value);
            if (port < 1 || port > 65535) {
                throw new NumberFormatException();
            }
            return port;
        } catch (NumberFormatException ignored) {
            throw RegistrationRules.invalid("annotation.port", "must be an integer in 1-65535");
        }
    }

    private Map<String, String> annotationMetadata(List<String> entries) {
        if (entries == null || entries.size() > 16) {
            throw RegistrationRules.invalid("annotation.metadata", "must contain at most 16 entries");
        }
        Map<String, String> result = new LinkedHashMap<>();
        for (String entry : entries) {
            int separator = entry == null ? -1 : entry.indexOf('=');
            if (separator < 1) {
                throw RegistrationRules.invalid("annotation.metadata", "entries must use key=value syntax");
            }
            String key = entry.substring(0, separator);
            String value = entry.substring(separator + 1);
            RegistrationRules.metadataEntry(key, value);
            if (result.putIfAbsent(key, value) != null) {
                throw RegistrationRules.invalid("annotation.metadata", "must not contain duplicate keys");
            }
        }
        return result;
    }

    private String inherit(String value, String defaultValue, String field) {
        if (value == null) {
            throw RegistrationRules.invalid(field, "must be empty or a valid override");
        }
        return value.isEmpty() ? defaultValue : value;
    }

    private record InstanceIdentity(String service, String group, String ip, int port) { }
}
