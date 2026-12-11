package com.pppp.argusgate.sdk.lifecycle;

import com.pppp.argusgate.sdk.config.ArgusGateSdkProperties;
import com.pppp.argusgate.sdk.config.SdkConfigurationValidator;
import com.pppp.argusgate.sdk.registration.EndpointCompiler;
import com.pppp.argusgate.sdk.registration.EndpointDefinition;
import com.pppp.argusgate.sdk.registration.ServiceRegistrar;
import com.pppp.argusgate.sdk.scan.AnnotatedEndpointScanner;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.context.event.ApplicationFailedEvent;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.web.context.WebServerInitializedEvent;
import org.springframework.context.ApplicationEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.SmartLifecycle;

import java.util.List;

/** Adapts main-context readiness, web port observation and Spring shutdown to the registrar. */
public final class SdkApplicationLifecycle implements SmartLifecycle,
        SmartInitializingSingleton, ApplicationListener<ApplicationEvent>, DisposableBean {
    private final ConfigurableApplicationContext context;
    private final ArgusGateSdkProperties properties;
    private final AnnotatedEndpointScanner scanner;
    private final EndpointCompiler compiler;
    private final ServiceRegistrar registrar;
    private List<EndpointDefinition> definitions = List.of();
    private volatile Integer httpPort;
    private volatile boolean running;
    private volatile boolean stopping;

    public SdkApplicationLifecycle(ConfigurableApplicationContext context,
                                   ArgusGateSdkProperties properties,
                                   AnnotatedEndpointScanner scanner,
                                   EndpointCompiler compiler,
                                   ServiceRegistrar registrar) {
        new SdkConfigurationValidator().validate(properties);
        this.context = context;
        this.properties = properties;
        this.scanner = scanner;
        this.compiler = compiler;
        this.registrar = registrar;
    }

    @Override
    public void afterSingletonsInstantiated() {
        definitions = scanner.scan();
    }

    @Override
    public void onApplicationEvent(ApplicationEvent event) {
        if (event instanceof WebServerInitializedEvent web && web.getApplicationContext() == context) {
            httpPort = web.getWebServer().getPort();
        } else if (event instanceof ApplicationReadyEvent ready
                && ready.getApplicationContext() == context && !stopping) {
            registrar.register(compiler.compile(definitions, properties, httpPort));
        } else if (event instanceof ApplicationFailedEvent failed && failed.getApplicationContext() == context) {
            stopping = true;
            registrar.closeAsync();
        }
    }

    @Override
    public void start() {
        if (!stopping) {
            running = true;
        }
    }

    @Override
    public void stop(Runnable callback) {
        stopping = true;
        registrar.closeAsync().whenComplete((ignored, failure) -> {
            running = false;
            callback.run();
        });
    }

    @Override
    public void stop() {
        stopping = true;
        registrar.close();
        running = false;
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        return Integer.MAX_VALUE;
    }

    @Override
    public void destroy() {
        stop();
    }
}
