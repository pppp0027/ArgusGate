package com.pppp.argusgate.core.config;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

import org.springframework.boot.origin.Origin;
import org.springframework.boot.origin.OriginLookup;
import org.springframework.boot.origin.TextResourceOrigin;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.Resource;
import org.yaml.snakeyaml.nodes.Node;

/**
 * Targeted strictness for route configuration, before Spring's relaxed binding can erase spelling
 * and shape errors. Coordinates property-source precedence with {@link RouteYamlSchema},
 * {@link RouteYamlTree}, and {@link RouteYamlNodeValidator}; other application sections retain
 * Spring's default relaxed binding.
 */
public final class GatewayRouteYamlValidator {

    private GatewayRouteYamlValidator() {
    }

    public static void validate(ConfigurableEnvironment environment) {
        for (PropertySource<?> source : environment.getPropertySources()) {
            if (!(source instanceof EnumerablePropertySource<?> enumerable)) {
                continue;
            }
            Map<Resource, Set<Integer>> resources = new LinkedHashMap<>();
            Set<String> objects = new LinkedHashSet<>();
            Set<String> paths = new LinkedHashSet<>();
            for (String name : enumerable.getPropertyNames()) {
                if (!RouteYamlSchema.isUnderRoutes(name)) {
                    continue;
                }
                paths.add(name);
                if (RouteYamlSchema.ROOT.equals(name)) {
                    throw RouteYamlSchema.invalid(RouteYamlSchema.ROOT, "must be a nonempty indexed route list");
                }
                String fieldPath = RouteYamlSchema.parseRouteProperty(name).fieldPath();
                if (RouteYamlSchema.isObjectPath(fieldPath)) {
                    objects.add(name);
                }
                Origin origin = OriginLookup.getOrigin(source, name);
                if (origin instanceof TextResourceOrigin textOrigin) {
                    resources.computeIfAbsent(textOrigin.getResource(), ignored -> new HashSet<>())
                            .add(textOrigin.getLocation().getLine());
                }
            }
            for (String object : objects) {
                Object value = source.getProperty(object);
                if (value != null || paths.stream().noneMatch(path -> path.startsWith(object + "."))) {
                    throw RouteYamlSchema.invalid(object, "must be a nonempty object");
                }
            }
            if (!paths.isEmpty()) {
                resources.forEach((resource, activeLines) -> {
                    for (Node routesNode : RouteYamlTree.extractActiveRouteNodes(resource, activeLines)) {
                        RouteYamlNodeValidator.validateRoutes(routesNode, environment);
                    }
                });
                // Spring binds lists from the highest-priority source that declares them; it does
                // not merge route entries from lower-priority profile documents or imported files.
                return;
            }
        }
    }
}
