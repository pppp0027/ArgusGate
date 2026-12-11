package com.pppp.argusgate.sdk.scan;

import com.pppp.argusgate.sdk.annotation.ArgusGateService;
import com.pppp.argusgate.sdk.registration.EndpointDefinition;
import org.springframework.aop.framework.AopProxyUtils;
import org.springframework.beans.factory.FactoryBean;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.core.annotation.MergedAnnotations;
import org.springframework.core.annotation.RepeatableContainers;
import org.springframework.core.env.Environment;
import org.springframework.util.ClassUtils;

import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Discovers resolved endpoint declarations from local Bean types without creating Beans. */
public final class AnnotatedEndpointScanner {
    private final ConfigurableListableBeanFactory beanFactory;
    private final Environment environment;

    public AnnotatedEndpointScanner(ConfigurableListableBeanFactory beanFactory, Environment environment) {
        this.beanFactory = beanFactory;
        this.environment = environment;
    }

    public List<EndpointDefinition> scan() {
        Set<EndpointDefinition> definitions = new LinkedHashSet<>();
        Set<String> names = new LinkedHashSet<>(Arrays.asList(beanFactory.getBeanDefinitionNames()));
        names.addAll(Arrays.asList(beanFactory.getSingletonNames()));
        try {
            for (String name : names) {
                Object singleton = beanFactory.getSingleton(name);
                Class<?> type = singleton == null || singleton instanceof FactoryBean<?>
                        ? beanFactory.getType(name, false) : AopProxyUtils.ultimateTargetClass(singleton);
                if (type == null) {
                    continue;
                }
                MergedAnnotations.from(ClassUtils.getUserClass(type), MergedAnnotations.SearchStrategy.TYPE_HIERARCHY,
                                RepeatableContainers.standardRepeatables())
                        .stream(ArgusGateService.class)
                        .map(annotation -> annotation.synthesize())
                        .map(this::resolve)
                        .forEach(definitions::add);
            }
        } catch (RuntimeException ignored) {
            throw new IllegalStateException("ArgusGate SDK endpoint scanning failed; check annotation types and placeholders");
        }
        if (definitions.isEmpty()) {
            throw new IllegalStateException("ArgusGate SDK requires at least one annotated endpoint in the current context");
        }
        return definitions.stream()
                .sorted(Comparator.comparing(EndpointDefinition::service)
                        .thenComparing(definition -> definition.protocol().name())
                        .thenComparing(EndpointDefinition::group)
                        .thenComparing(EndpointDefinition::port))
                .toList();
    }

    private EndpointDefinition resolve(ArgusGateService annotation) {
        return new EndpointDefinition(resolve(annotation.service()), annotation.protocol(), resolve(annotation.group()),
                resolve(annotation.port()), resolve(annotation.weight()), resolve(annotation.version()),
                Arrays.stream(annotation.metadata()).map(this::resolve).toList());
    }

    private String resolve(String value) {
        return environment.resolveRequiredPlaceholders(value);
    }
}
