package com.pppp.argusgate.core.config;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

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
 * SnakeYAML AST extractor for active route documents. Retains duplicate-key detection, YAML merge
 * resolution, and original scalar tags that Spring property flattening cannot preserve.
 */
final class RouteYamlTree {

    enum MappingScope {
        ROOT,
        ARGUSGATE,
        STRICT
    }

    private RouteYamlTree() {
    }

    static List<Node> extractActiveRouteNodes(Resource resource, Set<Integer> activeLines) {
        String filename = resource.getFilename();
        if (filename != null && !filename.endsWith(".yml") && !filename.endsWith(".yaml")) {
            return List.of();
        }
        List<Node> routeNodes = new ArrayList<>();
        try (Reader reader = new InputStreamReader(resource.getInputStream(), StandardCharsets.UTF_8)) {
            for (Node document : new Yaml().composeAll(reader)) {
                if (activeLines.stream().anyMatch(line -> line >= document.getStartMark().getLine()
                        && line <= document.getEndMark().getLine())) {
                    Node extracted = extractRoutesNode(document);
                    if (extracted != null) {
                        routeNodes.add(extracted);
                    }
                }
            }
            return routeNodes;
        } catch (IOException exception) {
            throw new IllegalStateException("cannot read YAML configuration for route validation");
        } catch (YAMLException exception) {
            // SnakeYAML's snippets can contain values from unrelated sections.
            throw RouteYamlSchema.invalid(RouteYamlSchema.ROOT, "contains invalid YAML");
        }
    }

    /** Resolve YAML merges with explicit-key override and first-map-wins sequence precedence. */
    static Map<String, Node> resolveMapping(MappingNode mapping, String path, MappingScope scope) {
        return resolveEntries(mapping, path, scope, new HashSet<>());
    }

    private static Node extractRoutesNode(Node document) {
        if (!(document instanceof MappingNode root)) {
            return null;
        }
        Map<String, Node> rootEntries = resolveMapping(root, "argusgate", MappingScope.ROOT);
        Map<String, Node> routeEntries = new LinkedHashMap<>();
        rootEntries.forEach((key, value) -> {
            if (RouteYamlSchema.isUnderRoutes(key)) {
                routeEntries.put(key, value);
            }
        });
        Node routesNode = rootEntries.get(RouteYamlSchema.ROOT);
        Node argusgateNode = rootEntries.get("argusgate");
        if (argusgateNode instanceof MappingNode argusgate) {
            Map<String, Node> gatewayEntries = resolveMapping(argusgate, RouteYamlSchema.ROOT, MappingScope.ARGUSGATE);
            gatewayEntries.forEach((key, value) -> {
                String fullKey = "argusgate." + key;
                if (RouteYamlSchema.isUnderRoutes(fullKey) && routeEntries.putIfAbsent(fullKey, value) != null) {
                    throw RouteYamlSchema.invalid(fullKey, "is duplicated");
                }
            });
            Node nestedRoutes = gatewayEntries.get("routes");
            if (nestedRoutes != null && routesNode != null) {
                throw RouteYamlSchema.invalid(RouteYamlSchema.ROOT, "is duplicated");
            }
            if (nestedRoutes != null) {
                routesNode = nestedRoutes;
            }
        }
        return expandFlatRoutes(routeEntries, routesNode);
    }

    /** Rebuild only route paths, retaining the original scalar tags that Spring flattening loses. */
    private static Node expandFlatRoutes(Map<String, Node> values, Node routesNode) {
        Map<Integer, Map<String, Node>> routes = new TreeMap<>();
        for (var entry : values.entrySet()) {
            String name = entry.getKey();
            if (RouteYamlSchema.ROOT.equals(name)) {
                continue;
            }
            RouteYamlSchema.RoutePropertyKey parsed = RouteYamlSchema.parseRouteProperty(name);
            Map<String, Node> route = routes.computeIfAbsent(parsed.index(), ignored -> new LinkedHashMap<>());
            insertField(route, parsed.fieldPath(), entry.getValue(),
                    RouteYamlSchema.ROOT + "[" + parsed.index() + "]", values.size());
        }
        if (routes.isEmpty()) {
            return routesNode;
        }
        if (routesNode != null) {
            throw RouteYamlSchema.invalid(RouteYamlSchema.ROOT, "is duplicated between list and indexed YAML keys");
        }
        List<Node> result = new ArrayList<>();
        for (var entry : routes.entrySet()) {
            if (entry.getKey() != result.size()) {
                throw RouteYamlSchema.invalid(RouteYamlSchema.ROOT, "must use consecutive list indexes starting at zero");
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
                throw RouteYamlSchema.invalid(path + "." + parent, "must be an object");
            }
            Map<String, Node> children = existing == null ? new LinkedHashMap<>()
                    : resolveMapping((MappingNode) existing, path + "." + parent, MappingScope.STRICT);
            insertField(children, name.substring(dot + 1), value, path + "." + parent, keyCount);
            fields.put(parent, mapping(children));
            return;
        }
        String listName = name.startsWith("parameter-types[") ? "parameter-types" : "methods";
        Integer listIndex = RouteYamlSchema.matchListIndex(name, path, listName);
        if (listIndex != null) {
            Node existing = fields.get(listName);
            if (listIndex >= keyCount || existing != null && !(existing instanceof SequenceNode)) {
                throw RouteYamlSchema.invalid(path + "." + listName, "must be an indexed list");
            }
            List<Node> items = existing == null ? new ArrayList<>()
                    : new ArrayList<>(((SequenceNode) existing).getValue());
            while (items.size() <= listIndex) {
                items.add(null);
            }
            if (items.set(listIndex, value) != null) {
                throw RouteYamlSchema.invalid(path + "." + name, "is duplicated");
            }
            fields.put(listName, new SequenceNode(Tag.SEQ, items, DumperOptions.FlowStyle.BLOCK));
        } else if (fields.putIfAbsent(name, value) != null) {
            throw RouteYamlSchema.invalid(path + "." + name, "is duplicated");
        }
    }

    private static MappingNode mapping(Map<String, Node> fields) {
        List<NodeTuple> tuples = new ArrayList<>();
        fields.forEach((key, value) -> tuples.add(new NodeTuple(
                new ScalarNode(Tag.STR, key, null, null, DumperOptions.ScalarStyle.PLAIN), value)));
        return new MappingNode(Tag.MAP, tuples, DumperOptions.FlowStyle.BLOCK);
    }

    private static Map<String, Node> resolveEntries(MappingNode mapping, String path, MappingScope scope,
                                                    Set<Node> visiting) {
        if (!visiting.add(mapping)) {
            throw RouteYamlSchema.invalid(path, "must not contain recursive YAML merges");
        }
        try {
            Map<String, Node> merged = new LinkedHashMap<>();
            Map<String, Node> explicit = new LinkedHashMap<>();
            Set<String> seen = new HashSet<>();
            for (NodeTuple entry : mapping.getValue()) {
                if (!(entry.getKeyNode() instanceof ScalarNode key)) {
                    if (scope == MappingScope.STRICT) {
                        throw RouteYamlSchema.invalid(path, "has an unsupported mapping key");
                    }
                    continue;
                }
                boolean merge = Tag.MERGE.equals(key.getTag());
                if (isKeyChecked(scope, key.getValue())
                        && (!seen.add(key.getValue()) || (!merge && !Tag.STR.equals(key.getTag())))) {
                    throw RouteYamlSchema.invalid(scope == MappingScope.STRICT ? path + "." + key.getValue() : path,
                            "is duplicated or has an unsupported mapping key");
                }
                if (merge) {
                    Node value = entry.getValueNode();
                    if (value instanceof SequenceNode sequence) {
                        for (Node item : sequence.getValue()) {
                            merge(merged, item, path, scope, visiting);
                        }
                    } else {
                        merge(merged, value, path, scope, visiting);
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

    private static boolean isKeyChecked(MappingScope scope, String key) {
        return switch (scope) {
            case STRICT -> true;
            case ROOT -> "argusgate".equals(key) || RouteYamlSchema.isUnderRoutes(key);
            case ARGUSGATE -> "routes".equals(key) || RouteYamlSchema.isUnderRoutes("argusgate." + key);
        };
    }

    private static void merge(Map<String, Node> target, Node value, String path, MappingScope scope,
                              Set<Node> visiting) {
        if (!(value instanceof MappingNode mapping)) {
            throw RouteYamlSchema.invalid(path, "has an invalid YAML merge");
        }
        resolveEntries(mapping, path, scope, visiting).forEach(target::putIfAbsent);
    }
}
