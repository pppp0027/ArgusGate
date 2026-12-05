package com.pppp.argusgate.model.route;

import java.net.URI;

/** A route selects either an explicit HTTP endpoint or a discovered service. */
public sealed interface UpstreamTarget permits UpstreamTarget.Static, UpstreamTarget.Service {
    URI uri();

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
