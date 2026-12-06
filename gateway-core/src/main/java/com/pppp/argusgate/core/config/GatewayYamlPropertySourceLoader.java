package com.pppp.argusgate.core.config;

import java.io.IOException;
import java.util.List;

import org.springframework.boot.env.PropertySourceLoader;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.Ordered;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.Resource;
import org.yaml.snakeyaml.error.MarkedYAMLException;
import org.yaml.snakeyaml.error.YAMLException;

/**
 * Error-sanitizing wrapper around Spring Boot's {@link YamlPropertySourceLoader}.
 *
 * <p>Its sole responsibility is to preserve Spring Boot's YAML loading semantics, profile
 * document handling, and property source order while preventing SnakeYAML syntax exceptions
 * from leaking source snippets, raw configuration values, or credentials into failure logs.
 * Route schema validation is handled separately by {@link GatewayRouteYamlValidator}.
 */
public final class GatewayYamlPropertySourceLoader implements PropertySourceLoader, Ordered {

    private static final int MAX_RESOURCE_ID_LENGTH = 120;
    private final YamlPropertySourceLoader delegate = new YamlPropertySourceLoader();

    @Override
    public String[] getFileExtensions() {
        return delegate.getFileExtensions();
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }

    @Override
    public List<PropertySource<?>> load(String name, Resource resource) throws IOException {
        try {
            return delegate.load(name, resource);
        } catch (YAMLException exception) {
            String location = "";
            if (exception instanceof MarkedYAMLException marked && marked.getProblemMark() != null) {
                location = " at line " + (marked.getProblemMark().getLine() + 1)
                        + " column " + (marked.getProblemMark().getColumn() + 1);
            }
            // Neither retain the parser cause nor call its message/toString: both can contain raw YAML text.
            throw new IllegalArgumentException("YAML configuration resource "
                    + safeResourceId(name, resource) + location + " cannot be loaded due to invalid YAML");
        }
    }

    private static String safeResourceId(String name, Resource resource) {
        String candidate = resource == null ? null : resource.getFilename();
        if (candidate == null || candidate.isBlank()) {
            candidate = name;
        }
        if (candidate == null || candidate.isBlank()) {
            return "unknown";
        }
        int slash = Math.max(candidate.lastIndexOf('/'), candidate.lastIndexOf('\\'));
        String basename = slash >= 0 ? candidate.substring(slash + 1) : candidate;
        String safe = basename.replaceAll("[^A-Za-z0-9._-]", "_");
        if (safe.isEmpty()) {
            return "unknown";
        }
        return safe.length() <= MAX_RESOURCE_ID_LENGTH ? safe : safe.substring(0, MAX_RESOURCE_ID_LENGTH);
    }
}
