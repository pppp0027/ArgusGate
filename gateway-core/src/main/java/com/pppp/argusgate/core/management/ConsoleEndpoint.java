package com.pppp.argusgate.core.management;

import com.pppp.argusgate.core.config.GatewayConfigStore;
import com.pppp.argusgate.core.registry.ServiceDirectory;
import com.pppp.argusgate.core.registry.ServiceSubscriptionCoordinator;
import org.springframework.boot.actuate.endpoint.annotation.ReadOperation;
import org.springframework.boot.actuate.endpoint.annotation.Selector;
import org.springframework.boot.actuate.endpoint.web.WebEndpointResponse;
import org.springframework.boot.actuate.endpoint.web.annotation.WebEndpoint;
import org.springframework.lang.Nullable;

@WebEndpoint(id = "console")
public final class ConsoleEndpoint {
    private final ConsoleMetricsSampler metrics;
    private final GatewayConfigStore configs;
    private final ServiceDirectory directory;
    private final ServiceSubscriptionCoordinator discovery;

    ConsoleEndpoint(ConsoleMetricsSampler metrics, GatewayConfigStore configs, ServiceDirectory directory,
                    ServiceSubscriptionCoordinator discovery) {
        this.metrics = metrics;
        this.configs = configs;
        this.directory = directory;
        this.discovery = discovery;
    }

    @ReadOperation
    public WebEndpointResponse<?> read(@Selector String resource, @Nullable String window,
                                       @Nullable Integer page, @Nullable Integer size) {
        return switch (resource) {
            case "metrics" -> metrics(window == null ? "5m" : window);
            case "instances" -> instances(page == null ? 1 : page, size == null ? 50 : size);
            default -> new WebEndpointResponse<>(404);
        };
    }

    private WebEndpointResponse<?> metrics(String window) {
        try {
            return new WebEndpointResponse<>(metrics.snapshot(window));
        } catch (IllegalArgumentException invalidWindow) {
            return new WebEndpointResponse<>(400);
        }
    }

    private WebEndpointResponse<?> instances(int page, int size) {
        if (page < 1 || size < 1 || size > 100) {
            return new WebEndpointResponse<>(400);
        }
        return new WebEndpointResponse<>(ConsoleInstancesSnapshot.read(
                configs.current().referencedServices(), directory, discovery, page, size));
    }
}
