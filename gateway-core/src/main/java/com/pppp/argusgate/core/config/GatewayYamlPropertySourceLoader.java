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

/** Retains Spring's YAML semantics while preventing parser snippets from escaping ConfigData loading. */
public final class GatewayYamlPropertySourceLoader implements PropertySourceLoader, Ordered {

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
                location = " at YAML line " + (marked.getProblemMark().getLine() + 1)
                        + " column " + (marked.getProblemMark().getColumn() + 1);
            }
            // Neither retain the parser cause nor call its message/toString: both contain source text.
            throw new IllegalArgumentException("configuration field argusgate.routes" + location
                    + " cannot be loaded from invalid YAML");
        }
    }
}
