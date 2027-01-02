package com.pppp.argusgate.model.route;

import java.net.URI;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import javax.lang.model.SourceVersion;

/** A route selects a single HTTP endpoint, service, Dubbo method, LLM inference route or LLM model catalog. */
public sealed interface UpstreamTarget permits UpstreamTarget.Static, UpstreamTarget.Service,
        UpstreamTarget.Dubbo, UpstreamTarget.Llm, UpstreamTarget.LlmCatalog {
    default URI uri() {
        String kind = (this instanceof Llm || this instanceof LlmCatalog) ? "LLM" : "Dubbo";
        throw new IllegalStateException(kind + " target has no HTTP URI");
    }

    static UpstreamTarget parse(URI uri) {
        if (uri == null || uri.getScheme() == null) {
            throw new IllegalArgumentException("upstream-uri must declare an HTTP(S) or lb target");
        }
        if (uri.getScheme().equalsIgnoreCase("lb")) {
            if (uri.getRawAuthority() == null || !uri.getRawAuthority().matches("[A-Za-z0-9._-]+")
                    || uri.getRawQuery() != null || uri.getRawFragment() != null || uri.isOpaque()) {
                throw new IllegalArgumentException("upstream-uri lb target must contain a safe service name without port, credentials, query or fragment");
            }
            return new Service(uri.getRawAuthority(), uri.getRawPath());
        }
        return new Static(uri);
    }

    record Llm(List<LlmModel> models) implements UpstreamTarget {
        public Llm {
            if (models == null || models.isEmpty()) {
                throw new LlmModel.InvalidField("llm.models");
            }
            Set<String> names = new HashSet<>();
            for (int i = 0; i < models.size(); i++) {
                LlmModel model = models.get(i);
                if (model == null || !names.add(model.name())) {
                    throw new LlmModel.InvalidField("llm.models[" + i + "].name");
                }
            }
            models = List.copyOf(models);
        }
    }

    /** Dynamic read-only model catalog derived from authorized LLM routes in the active snapshot. */
    record LlmCatalog() implements UpstreamTarget {
        public static final LlmCatalog INSTANCE = new LlmCatalog();
    }

    /** Configuration allowlist only; no downstream class is loaded by the gateway. */
    record Dubbo(String serviceName, String interfaceName, String method, List<String> parameterTypes,
                 String group, String version, boolean idempotent) implements UpstreamTarget {
        private static final Set<String> SUPPORTED_TYPES = Set.of(
                "boolean", "java.lang.Boolean", "byte", "java.lang.Byte", "short", "java.lang.Short",
                "int", "java.lang.Integer", "long", "java.lang.Long", "float", "java.lang.Float",
                "double", "java.lang.Double", "java.math.BigDecimal", "java.lang.String",
                "java.util.List", "java.util.Map");

        public Dubbo {
            if (serviceName == null || !serviceName.matches("[A-Za-z0-9._-]+")) {
                throw new IllegalArgumentException("dubbo.service must contain a safe service name");
            }
            if (!qualifiedName(interfaceName)) {
                throw new IllegalArgumentException("dubbo.interface must be a Java fully qualified name");
            }
            if (method == null || !SourceVersion.isIdentifier(method)
                    || SourceVersion.isKeyword(method, SourceVersion.RELEASE_17) || method.startsWith("$")) {
                throw new IllegalArgumentException("dubbo.method must be a Java method name excluding generic entrypoints");
            }
            if (parameterTypes == null) {
                throw new IllegalArgumentException("dubbo.parameter-types must be explicitly set");
            }
            for (int index = 0; index < parameterTypes.size(); index++) {
                String type = parameterTypes.get(index);
                if (type == null || !(SUPPORTED_TYPES.contains(type) || businessType(type))) {
                    throw new IllegalArgumentException("dubbo.parameter-types[" + index + "] is unsupported");
                }
            }
            parameterTypes = List.copyOf(parameterTypes);
            if (group == null || version == null) {
                throw new IllegalArgumentException("dubbo.group and dubbo.version must not be null");
            }
        }

        private static boolean qualifiedName(String value) {
            return value != null && value.contains(".") && SourceVersion.isName(value, SourceVersion.RELEASE_17);
        }

        private static boolean businessType(String value) {
            return qualifiedName(value) && !value.startsWith("java.") && !value.startsWith("javax.")
                    && !value.startsWith("jdk.") && !value.startsWith("sun.") && !value.startsWith("com.sun.");
        }
    }

    record Static(URI uri) implements UpstreamTarget {
        public Static {
            if (uri == null || uri.getScheme() == null
                    || !(uri.getScheme().equalsIgnoreCase("http") || uri.getScheme().equalsIgnoreCase("https"))
                    || uri.getHost() == null || uri.getPort() < -1 || uri.getPort() == 0 || uri.getPort() > 65535
                    || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null) {
                throw new IllegalArgumentException("upstream-uri must be an HTTP(S) origin or base path without credentials, query or fragment");
            }
        }
    }

    record Service(String serviceName, String rawBasePath) implements UpstreamTarget {
        public Service {
            if (serviceName == null || !serviceName.matches("[A-Za-z0-9._-]+")) {
                throw new IllegalArgumentException("upstream-uri service name must contain only letters, digits, dots, underscores or hyphens");
            }
            rawBasePath = rawBasePath == null ? "" : rawBasePath;
            try {
                URI parsed = URI.create("lb://" + serviceName + rawBasePath);
                if ((!rawBasePath.isEmpty() && !rawBasePath.startsWith("/"))
                        || !serviceName.equals(parsed.getRawAuthority())
                        || !rawBasePath.equals(parsed.getRawPath())
                        || parsed.getRawQuery() != null || parsed.getRawFragment() != null) {
                    throw new IllegalArgumentException();
                }
            } catch (IllegalArgumentException exception) {
                throw new IllegalArgumentException("upstream-uri service base path must be a valid URI path");
            }
        }

        @Override
        public URI uri() {
            return URI.create("lb://" + serviceName + rawBasePath);
        }
    }
}
