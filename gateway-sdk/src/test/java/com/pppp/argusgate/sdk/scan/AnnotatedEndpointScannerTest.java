package com.pppp.argusgate.sdk.scan;

import com.pppp.argusgate.sdk.annotation.ArgusGateProtocol;
import com.pppp.argusgate.sdk.annotation.ArgusGateService;
import com.pppp.argusgate.sdk.registration.EndpointDefinition;
import org.junit.jupiter.api.Test;
import org.springframework.aop.TargetSource;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.FactoryBean;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.env.MapPropertySource;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AnnotatedEndpointScannerTest {
    @Test
    void findsDirectRepeatedMetaSuperclassAndInterfaceAnnotationsAndDeduplicates() {
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBean("direct", Direct.class);
            context.registerBean("repeated", Repeated.class);
            context.registerBean("composed", Composed.class);
            context.registerBean("inherited", Inherited.class);
            context.registerBean("interfaces", ImplementsAnnotated.class);
            context.registerBean("duplicate", DuplicateInheritance.class);
            context.refresh();
            List<EndpointDefinition> endpoints = scanner(context).scan();
            assertThat(endpoints).extracting(EndpointDefinition::service)
                    .containsExactly("direct", "inherited", "interface", "meta", "repeat-a", "repeat-b");
            assertThatThrownBy(endpoints::clear).isInstanceOf(UnsupportedOperationException.class);
        }
    }

    @Test
    void scansJdkAndClassProxyTargetAnnotationsWithoutInvokingTarget() {
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            ProxyFactory jdkFactory = new ProxyFactory(new ProxyTarget());
            jdkFactory.setInterfaces(UnannotatedInterface.class);
            ProxyFactory classFactory = new ProxyFactory(new ClassProxyTarget());
            classFactory.setProxyTargetClass(true);
            context.getBeanFactory().registerSingleton("jdkProxy", jdkFactory.getProxy());
            context.getBeanFactory().registerSingleton("classProxy", classFactory.getProxy());
            context.refresh();
            assertThat(scanner(context).scan()).extracting(EndpointDefinition::service)
                    .containsExactly("class-proxy", "jdk-proxy");
        }
    }

    @Test
    void followsNestedSingletonProxiesToTheUltimateAnnotatedTargetClass() {
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            ProxyFactory inner = new ProxyFactory(new ProxyTarget());
            inner.setInterfaces(UnannotatedInterface.class);
            ProxyFactory outer = new ProxyFactory(inner.getProxy());
            outer.setInterfaces(UnannotatedInterface.class);
            context.getBeanFactory().registerSingleton("nestedProxy", outer.getProxy());
            context.refresh();
            assertThat(scanner(context).scan()).extracting(EndpointDefinition::service).containsExactly("jdk-proxy");
        }
    }

    @Test
    void doesNotAcquireLazyProxyTargetsWhilePredictingTheirClass() {
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            ProxyFactory factory = new ProxyFactory();
            factory.setInterfaces(UnannotatedInterface.class);
            factory.setTargetSource(new TargetSource() {
                @Override public Class<?> getTargetClass() { return ProxyTarget.class; }
                @Override public boolean isStatic() { return false; }
                @Override public Object getTarget() { throw new AssertionError("lazy target must not be acquired"); }
                @Override public void releaseTarget(Object target) { throw new AssertionError("target was not acquired"); }
            });
            context.getBeanFactory().registerSingleton("lazyTargetProxy", factory.getProxy());
            context.refresh();
            assertThat(scanner(context).scan()).extracting(EndpointDefinition::service).containsExactly("jdk-proxy");
        }
    }

    @Test
    void neverCreatesLazyBeansDuringTypeScanning() {
        AtomicInteger creations = new AtomicInteger();
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBean("lazy", Direct.class, () -> {
                creations.incrementAndGet();
                return new Direct();
            }, definition -> definition.setLazyInit(true));
            context.refresh();
            assertThat(scanner(context).scan()).extracting(EndpointDefinition::service).containsExactly("direct");
            assertThat(creations).hasValue(0);
            assertThat(context.getBeanFactory().containsSingleton("lazy")).isFalse();
        }
    }

    @Test
    void predictsLazyBeanMethodReturnTypeWithoutCreatingIt() {
        new ApplicationContextRunner().withUserConfiguration(LazyConfiguration.class).run(context -> {
            assertThat(context.getBeanFactory().containsSingleton("lazyEndpoint")).isFalse();
            assertThat(new AnnotatedEndpointScanner(context.getBeanFactory(), context.getEnvironment()).scan())
                    .extracting(EndpointDefinition::service).containsExactly("direct");
            assertThat(context.getBeanFactory().containsSingleton("lazyEndpoint")).isFalse();
        });
    }

    @Test
    void doesNotInstantiateLazyFactoryBeansToDiscoverTheirProduct() {
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBean("direct", Direct.class);
            RootBeanDefinition factory = new RootBeanDefinition(LazyEndpointFactory.class);
            factory.setLazyInit(true);
            context.registerBeanDefinition("lazyFactory", factory);
            context.refresh();
            assertThat(scanner(context).scan()).extracting(EndpointDefinition::service).containsExactly("direct");
            assertThat(context.getBeanFactory().containsSingleton("lazyFactory")).isFalse();
        }
    }

    @Test
    void usesExistingFactoryBeanProductTypeWithoutCreatingProduct() {
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.getBeanFactory().registerSingleton("factory", new ExistingEndpointFactory());
            context.refresh();
            assertThat(scanner(context).scan()).extracting(EndpointDefinition::service).containsExactly("direct");
        }
    }

    @Test
    void resolvesAllStringPropertiesAndMetadataUsingEnvironment() {
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", Map.of(
                    "endpoint.service", "resolved", "endpoint.group", "custom", "endpoint.port", "20880",
                    "endpoint.weight", "2.5", "endpoint.version", "v2", "endpoint.key", "zone", "endpoint.value", "east")));
            context.registerBean("placeholder", Placeholder.class);
            context.refresh();
            assertThat(scanner(context).scan()).containsExactly(new EndpointDefinition("resolved", ArgusGateProtocol.DUBBO,
                    "custom", "20880", "2.5", "v2", List.of("zone=east", "fallback=default")));
        }
    }

    @Test
    void missingPlaceholderFailsWithoutLeakingResolvedValuesOrCause() {
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", Map.of("sensitive.prefix", "sensitive-value")));
            context.registerBean("broken", MissingPlaceholder.class);
            context.refresh();
            assertThatThrownBy(() -> scanner(context).scan()).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("placeholders").hasMessageNotContaining("sensitive-value").hasMessageNotContaining("missing.secret")
                    .hasNoCause();
        }
    }

    @Test
    void scansOnlyLocalContextAndFailsSafelyWhenItHasNoEndpoints() {
        try (GenericApplicationContext parent = new GenericApplicationContext()) {
            parent.registerBean("parentEndpoint", Direct.class);
            parent.refresh();
            try (GenericApplicationContext child = new GenericApplicationContext(parent)) {
                child.registerBean("local", Composed.class);
                child.refresh();
                assertThat(scanner(child).scan()).extracting(EndpointDefinition::service).containsExactly("meta");
            }
            try (GenericApplicationContext emptyChild = new GenericApplicationContext(parent)) {
                emptyChild.refresh();
                assertThatThrownBy(() -> scanner(emptyChild).scan()).isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("at least one").hasNoCause();
            }
        }
    }

    @Test
    void sortsDeclarationsByServiceProtocolGroupAndPort() {
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBean("ordered", Unsorted.class);
            context.refresh();
            List<EndpointDefinition> definitions = scanner(context).scan();
            assertThat(definitions).extracting(EndpointDefinition::service).containsExactly("a", "a", "a", "a", "z");
            assertThat(definitions.subList(0, 2)).extracting(EndpointDefinition::port).containsExactly("20880", "20881");
            assertThat(definitions.subList(2, 4)).extracting(EndpointDefinition::group).containsExactly("a", "z");
        }
    }

    private AnnotatedEndpointScanner scanner(GenericApplicationContext context) {
        return new AnnotatedEndpointScanner(context.getBeanFactory(), context.getEnvironment());
    }

    @ArgusGateService(service = "direct")
    static class Direct { }

    @ArgusGateService(service = "repeat-b")
    @ArgusGateService(service = "repeat-a")
    static class Repeated { }

    @Target(ElementType.TYPE)
    @Retention(RetentionPolicy.RUNTIME)
    @ArgusGateService(service = "meta")
    @interface ComposedEndpoint { }

    @ComposedEndpoint
    static class Composed { }

    @ArgusGateService(service = "inherited")
    static class Parent { }
    static class Inherited extends Parent { }

    @ArgusGateService(service = "interface")
    interface AnnotatedInterface { }
    static class ImplementsAnnotated implements AnnotatedInterface { }

    @ArgusGateService(service = "interface")
    static class AnnotatedParent { }
    @ArgusGateService(service = "interface")
    static class DuplicateInheritance extends AnnotatedParent implements AnnotatedInterface { }

    interface UnannotatedInterface { void execute(); }
    @ArgusGateService(service = "jdk-proxy")
    static class ProxyTarget implements UnannotatedInterface {
        @Override public void execute() { throw new AssertionError("target must not be called"); }
    }
    @ArgusGateService(service = "class-proxy")
    static class ClassProxyTarget { public void execute() { throw new AssertionError("target must not be called"); } }

    @ArgusGateService(service = "${endpoint.service}", protocol = ArgusGateProtocol.DUBBO,
            group = "${endpoint.group}", port = "${endpoint.port}", weight = "${endpoint.weight}", version = "${endpoint.version}",
            metadata = {"${endpoint.key}=${endpoint.value}", "fallback=${missing:default}"})
    static class Placeholder { }

    @ArgusGateService(service = "${sensitive.prefix}-${missing.secret}")
    static class MissingPlaceholder { }

    @ArgusGateService(service = "z")
    @ArgusGateService(service = "a", group = "z")
    @ArgusGateService(service = "a", protocol = ArgusGateProtocol.DUBBO, port = "20881")
    @ArgusGateService(service = "a", protocol = ArgusGateProtocol.DUBBO, port = "20880")
    @ArgusGateService(service = "a", group = "a")
    static class Unsorted { }

    static class LazyEndpointFactory implements FactoryBean<Direct> {
        LazyEndpointFactory() { throw new AssertionError("factory must not be created for scanning"); }
        @Override public Direct getObject() { throw new AssertionError("product must not be created"); }
        @Override public Class<?> getObjectType() { return Direct.class; }
    }

    static class ExistingEndpointFactory implements FactoryBean<Direct> {
        @Override public Direct getObject() { throw new AssertionError("product must not be created for scanning"); }
        @Override public Class<?> getObjectType() { return Direct.class; }
    }

    @Configuration(proxyBeanMethods = false)
    static class LazyConfiguration {
        @Bean @Lazy
        Direct lazyEndpoint() { throw new AssertionError("lazy endpoint must not be created for scanning"); }
    }
}
