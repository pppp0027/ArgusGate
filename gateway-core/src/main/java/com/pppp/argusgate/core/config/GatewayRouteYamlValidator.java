package com.pppp.argusgate.core.config;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.boot.origin.Origin;
import org.springframework.boot.origin.OriginLookup;
import org.springframework.boot.origin.TextResourceOrigin;
import org.springframework.core.convert.ConversionException;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.Resource;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.error.YAMLException;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;
import org.yaml.snakeyaml.nodes.Tag;

/**
 * Targeted strictness for route configuration, before Spring's relaxed binding can erase spelling
 * and shape errors. Originating YAML supplies empty objects, duplicate keys and scalar types that
 * flattened properties cannot preserve. Other application sections retain their existing binding.
 */
public final class GatewayRouteYamlValidator {

    private static final String ROOT = "argusgate.routes";
    private static final Set<String> ROUTE_FIELDS = Set.of(
            "route-id", "path-pattern", "methods", "upstream-uri", "strip-prefix", "auth-policy",
            "rate-limit", "resilience");
    private static final Set<String> RATE_LIMIT_FIELDS = Set.of("capacity", "refill-tokens",
            "refill-period", "dimension");
    private static final Set<String> RESILIENCE_FIELDS = Set.of("timeout", "retry", "circuit-breaker");
    private static final Set<String> RETRY_FIELDS = Set.of("max-attempts", "initial-backoff", "max-backoff");
    private static final Set<String> CIRCUIT_BREAKER_FIELDS = Set.of("sliding-window-size", "minimum-calls",
            "failure-rate-threshold", "wait-duration-in-open-state", "permitted-calls-in-half-open");
    private static final Set<String> OBJECT_PATHS = Set.of(
            "rate-limit", "resilience", "resilience.retry", "resilience.circuit-breaker");
    private static final Set<String> ALLOWED = allAllowed();
    private static final Pattern ROUTE_PROPERTY = Pattern.compile(
            "argusgate\\.routes\\[(0|[1-9][0-9]*)](?:\\.(.+))?");
    private static final Pattern METHOD_PROPERTY = Pattern.compile("methods\\[(0|[1-9][0-9]*)]");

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
                if (!isUnderRoutes(name)) {
                    continue;
                }
                paths.add(name);
                if (ROOT.equals(name)) {
                    throw invalid(ROOT, "must be a nonempty indexed route list");
                }
                String path = propertyPath(name);
                if (OBJECT_PATHS.contains(path)) {
                    objects.add(name);
                }
                Origin origin = OriginLookup.getOrigin(source, name);
                if (origin instanceof TextResourceOrigin textOrigin) {
                    Resource resource = textOrigin.getResource();
                    resources.computeIfAbsent(resource, ignored -> new HashSet<>())
                            .add(textOrigin.getLocation().getLine());
                }
            }
            for (String object : objects) {
                Object value = source.getProperty(object);
                if (value != null || paths.stream().noneMatch(path -> path.startsWith(object + "."))) {
                    throw invalid(object, "must be a nonempty object");
                }
            }
            if (!paths.isEmpty()) {
                resources.forEach((resource, lines) -> validateResource(resource, lines, environment));
                // Spring binds lists from the highest-priority source that declares them; it does
                // not merge route entries from lower-priority profile documents or imported files.
                return;
            }
        }
    }

    private static String propertyPath(String name) {
        Matcher matcher = ROUTE_PROPERTY.matcher(name);
        if (!matcher.matches() || matcher.group(2) == null) {
            throw invalid(name, "must name a route field using a numeric list index");
        }
        String path = matcher.group(2);
        if (!ALLOWED.contains(path) && !METHOD_PROPERTY.matcher(path).matches()) {
            throw invalid(name, "is unsupported");
        }
        return path;
    }

    private static void validateResource(Resource resource, Set<Integer> lines,
                                         ConfigurableEnvironment environment) {
        String filename = resource.getFilename();
        if (filename != null && !filename.endsWith(".yml") && !filename.endsWith(".yaml")) {
            return;
        }
        try (Reader reader = new InputStreamReader(resource.getInputStream(), StandardCharsets.UTF_8)) {
            for (Node document : new Yaml().composeAll(reader)) {
                if (lines.stream().anyMatch(line -> line >= document.getStartMark().getLine()
                        && line <= document.getEndMark().getLine())) {
                    validateDocument(document, environment);
                }
            }
        } catch (IOException exception) {
            throw new IllegalStateException("cannot read YAML configuration for route validation");
        } catch (YAMLException exception) {
            // SnakeYAML's snippets can contain values from unrelated sections.
            throw invalid(ROOT, "contains invalid YAML");
        }
    }

    private static void validateDocument(Node document, ConfigurableEnvironment environment) {
        if (!(document instanceof MappingNode root)) {
            return;
        }
        Map<String, Node> rootEntries = entries(root, "argusgate", false, new HashSet<>());
        Map<String, Node> routeEntries = new LinkedHashMap<>();
        rootEntries.forEach((key, value) -> {
            if (isUnderRoutes(key)) {
                routeEntries.put(key, value);
            }
        });
        Node routesNode = rootEntries.get(ROOT);
        Node argusgateNode = rootEntries.get("argusgate");
        if (argusgateNode instanceof MappingNode argusgate) {
            Map<String, Node> gatewayEntries = entries(argusgate, ROOT, false, new HashSet<>());
            gatewayEntries.forEach((key, value) -> {
                if (isUnderRoutes("argusgate." + key)) {
                    if (routeEntries.putIfAbsent("argusgate." + key, value) != null) {
                        throw invalid("argusgate." + key, "is duplicated");
                    }
                }
            });
            Node nestedRoutes = gatewayEntries.get("routes");
            if (nestedRoutes != null && routesNode != null) {
                throw invalid(ROOT, "is duplicated");
            }
            if (nestedRoutes != null) {
                routesNode = nestedRoutes;
            }
        }
        routesNode = expandFlatRoutes(routeEntries, routesNode);
        if (routesNode == null) {
            return;
        }
        if (!(routesNode instanceof SequenceNode routes)) {
            throw invalid(ROOT, "must be a list");
        }
        if (routes.getValue().isEmpty()) {
            throw invalid(ROOT, "must not be empty");
        }
        for (int index = 0; index < routes.getValue().size(); index++) {
            String path = ROOT + "[" + index + "]";
            Map<String, Node> route = object(routes.getValue().get(index), path, ROUTE_FIELDS, false);
            for (var entry : route.entrySet()) {
                String field = path + "." + entry.getKey();
                switch (entry.getKey()) {
                    case "resilience" -> validateResilience(entry.getValue(), field, environment);
                    case "rate-limit" -> validatePolicy(entry.getValue(), field, RATE_LIMIT_FIELDS, environment);
                    case "methods" -> validateMethods(entry.getValue(), field);
                    case "strip-prefix" -> requireInteger(entry.getValue(), field, environment);
                    default -> requireScalar(entry.getValue(), field, Tag.STR);
                }
            }
        }
    }

    /** Rebuild only route paths, retaining the original scalar tags that Spring flattening loses. */
    private static Node expandFlatRoutes(Map<String, Node> values, Node routesNode) {
        Map<Integer, Map<String, Node>> routes = new TreeMap<>();
        for (var entry : values.entrySet()) {
            String name = entry.getKey();
            if (ROOT.equals(name)) {
                continue;
            }
            String field = propertyPath(name);
            Matcher matcher = ROUTE_PROPERTY.matcher(name);
            matcher.matches();
            int index = index(matcher.group(1), ROOT);
            Map<String, Node> route = routes.computeIfAbsent(index, ignored -> new LinkedHashMap<>());
            insertField(route, field, entry.getValue(), ROOT + "[" + index + "]", values.size());
        }
        if (routes.isEmpty()) {
            return routesNode;
        }
        if (routesNode != null) {
            throw invalid(ROOT, "is duplicated between list and indexed YAML keys");
        }
        List<Node> result = new ArrayList<>();
        for (var entry : routes.entrySet()) {
            if (entry.getKey() != result.size()) {
                throw invalid(ROOT, "must use consecutive list indexes starting at zero");
            }
            result.add(mapping(entry.getValue()));
        }
        return new SequenceNode(Tag.SEQ, result, DumperOptions.FlowStyle.BLOCK);
    }

    private static void insertField(Map<String, Node> fields, String name, Node value, String path, int keyCount) {
        int dot = name.indexOf('.');
        if (dot >= 0) {
            String parent = name.substring(0, dot);
            Node existing = fields.get(parent);
            if (existing != null && !(existing instanceof MappingNode)) {
                throw invalid(path + "." + parent, "must be an object");
            }
            Map<String, Node> children = existing == null ? new LinkedHashMap<>()
                    : entries((MappingNode) existing, path + "." + parent, true, new HashSet<>());
            insertField(children, name.substring(dot + 1), value, path + "." + parent, keyCount);
            fields.put(parent, mapping(children));
            return;
        }
        Matcher method = METHOD_PROPERTY.matcher(name);
        if (method.matches()) {
            int index = index(method.group(1), path + ".methods");
            Node existing = fields.get("methods");
            if (index >= keyCount || existing != null && !(existing instanceof SequenceNode)) {
                throw invalid(path + ".methods", "must be an indexed list");
            }
            List<Node> methods = existing == null ? new ArrayList<>()
                    : new ArrayList<>(((SequenceNode) existing).getValue());
            while (methods.size() <= index) {
                methods.add(null);
            }
            if (methods.set(index, value) != null) {
                throw invalid(path + "." + name, "is duplicated");
            }
            fields.put("methods", new SequenceNode(Tag.SEQ, methods, DumperOptions.FlowStyle.BLOCK));
        } else if (fields.putIfAbsent(name, value) != null) {
            throw invalid(path + "." + name, "is duplicated");
        }
    }

    private static int index(String value, String path) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException exception) {
            throw invalid(path, "has an unsupported list index");
        }
    }

    private static MappingNode mapping(Map<String, Node> fields) {
        List<NodeTuple> tuples = new ArrayList<>();
        fields.forEach((key, value) -> tuples.add(new NodeTuple(
                new ScalarNode(Tag.STR, key, null, null, DumperOptions.ScalarStyle.PLAIN), value)));
        return new MappingNode(Tag.MAP, tuples, DumperOptions.FlowStyle.BLOCK);
    }

    private static void validateResilience(Node value, String path, ConfigurableEnvironment environment) {
        Map<String, Node> policy = object(value, path, RESILIENCE_FIELDS, false);
        for (var entry : policy.entrySet()) {
            String field = path + "." + entry.getKey();
            switch (entry.getKey()) {
                case "retry" -> validatePolicy(entry.getValue(), field, RETRY_FIELDS, environment);
                case "circuit-breaker" -> validatePolicy(entry.getValue(), field, CIRCUIT_BREAKER_FIELDS, environment);
                case "timeout" -> requireDuration(entry.getValue(), field, environment);
                default -> throw invalid(field, "is unsupported");
            }
        }
    }

    private static void validatePolicy(Node value, String path, Set<String> fields,
                                       ConfigurableEnvironment environment) {
        Map<String, Node> policy = object(value, path, fields, true);
        for (var entry : policy.entrySet()) {
            String field = path + "." + entry.getKey();
            switch (entry.getKey()) {
                case "initial-backoff", "max-backoff", "wait-duration-in-open-state", "refill-period" ->
                        requireDuration(entry.getValue(), field, environment);
                case "dimension" -> requireScalar(entry.getValue(), field, Tag.STR);
                default -> requireInteger(entry.getValue(), field, environment);
            }
        }
    }

    private static Map<String, Node> object(Node value, String path, Set<String> allowed, boolean required) {
        if (!(value instanceof MappingNode mapping)) {
            throw invalid(path, "must be an object");
        }
        Map<String, Node> result = entries(mapping, path, true, new HashSet<>());
        if (result.isEmpty()) {
            throw invalid(path, "must not be empty");
        }
        for (String key : result.keySet()) {
            if (!allowed.contains(key)) {
                throw invalid(path + "." + key, "is unsupported");
            }
        }
        if (required) {
            for (String key : allowed) {
                if (!result.containsKey(key)) {
                    throw invalid(path + "." + key, "must be set");
                }
            }
        }
        return result;
    }

    /** Resolve YAML merges with explicit-key override and first-map-wins sequence precedence. */
    private static Map<String, Node> entries(MappingNode mapping, String path, boolean strict, Set<Node> visiting) {
        if (!visiting.add(mapping)) {
            throw invalid(path, "must not contain recursive YAML merges");
        }
        try {
            Map<String, Node> merged = new LinkedHashMap<>();
            Map<String, Node> explicit = new LinkedHashMap<>();
            Set<String> seen = new HashSet<>();
            for (NodeTuple entry : mapping.getValue()) {
                if (!(entry.getKeyNode() instanceof ScalarNode key)) {
                    if (strict) {
                        throw invalid(path, "has an unsupported mapping key");
                    }
                    continue;
                }
                boolean merge = Tag.MERGE.equals(key.getTag());
                boolean targetedParent = !strict && (key.getValue().equals(ROOT.equals(path) ? "routes" : "argusgate")
                        || isUnderRoutes(key.getValue()) || ROOT.equals(path) && isUnderRoutes("argusgate." + key.getValue()));
                if ((strict || targetedParent)
                        && (!seen.add(key.getValue()) || (!merge && !Tag.STR.equals(key.getTag())))) {
                    throw invalid(strict ? path + "." + key.getValue() : path,
                            "is duplicated or has an unsupported mapping key");
                }
                if (merge) {
                    Node value = entry.getValueNode();
                    if (value instanceof SequenceNode sequence) {
                        for (Node item : sequence.getValue()) {
                            merge(merged, item, path, strict, visiting);
                        }
                    } else {
                        merge(merged, value, path, strict, visiting);
                    }
                } else {
                    explicit.put(key.getValue(), entry.getValueNode());
                }
            }
            merged.putAll(explicit);
            return merged;
        } finally {
            visiting.remove(mapping);
        }
    }

    private static void merge(Map<String, Node> target, Node value, String path, boolean strict, Set<Node> visiting) {
        if (!(value instanceof MappingNode mapping)) {
            throw invalid(path, "has an invalid YAML merge");
        }
        entries(mapping, path, strict, visiting).forEach(target::putIfAbsent);
    }

    private static void validateMethods(Node value, String path) {
        if (!(value instanceof SequenceNode sequence)) {
            throw invalid(path, "must be a list");
        }
        for (int index = 0; index < sequence.getValue().size(); index++) {
            requireScalar(sequence.getValue().get(index), path + "[" + index + "]", Tag.STR);
        }
    }

    private static ScalarNode requireScalar(Node value, String path, Tag tag) {
        if (!(value instanceof ScalarNode scalar) || !tag.equals(scalar.getTag())) {
            throw invalid(path, Tag.INT.equals(tag) ? "must be an integer" : "must be a string");
        }
        return scalar;
    }

    private static void requireInteger(Node value, String path, ConfigurableEnvironment environment) {
        if (!(value instanceof ScalarNode scalar)
                || !(Tag.INT.equals(scalar.getTag()) || Tag.STR.equals(scalar.getTag())
                && scalar.getValue().contains("${"))) {
            throw invalid(path, "must be an integer");
        }
        try {
            ApplicationConversionService.getSharedInstance().convert(
                    environment.resolveRequiredPlaceholders(scalar.getValue()), Integer.class);
        } catch (IllegalArgumentException | ConversionException exception) {
            throw invalid(path, "must be an integer in the supported range");
        }
    }

    private static void requireDuration(Node value, String path, ConfigurableEnvironment environment) {
        if (!(value instanceof ScalarNode scalar)
                || !(Tag.STR.equals(scalar.getTag()) || Tag.INT.equals(scalar.getTag()))) {
            throw invalid(path, "must be a duration");
        }
        try {
            DurationStyle.detectAndParse(environment.resolveRequiredPlaceholders(scalar.getValue()));
        } catch (IllegalArgumentException | ArithmeticException exception) {
            throw invalid(path, "must be a duration");
        }
    }

    private static Set<String> allAllowed() {
        Set<String> allowed = new HashSet<>(ROUTE_FIELDS);
        for (String field : RATE_LIMIT_FIELDS) {
            allowed.add("rate-limit." + field);
        }
        for (String field : RESILIENCE_FIELDS) {
            allowed.add("resilience." + field);
        }
        for (String field : RETRY_FIELDS) {
            allowed.add("resilience.retry." + field);
        }
        for (String field : CIRCUIT_BREAKER_FIELDS) {
            allowed.add("resilience.circuit-breaker." + field);
        }
        return Set.copyOf(allowed);
    }

    private static boolean isUnderRoutes(String name) {
        return name.equals(ROOT) || name.startsWith(ROOT + ".") || name.startsWith(ROOT + "[");
    }

    private static IllegalArgumentException invalid(String path, String reason) {
        String safe = path.replaceAll("[^A-Za-z0-9._\\[\\]-]", "_");
        return new IllegalArgumentException("configuration field "
                + (safe.length() <= 200 ? safe : safe.substring(0, 200)) + " " + reason);
    }
}
