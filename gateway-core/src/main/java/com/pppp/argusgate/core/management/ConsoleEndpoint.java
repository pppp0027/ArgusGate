package com.pppp.argusgate.core.management;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Optional;
import java.util.stream.Collectors;

import com.pppp.argusgate.core.config.GatewayConfigSnapshot;
import com.pppp.argusgate.core.config.GatewayConfigStore;
import com.pppp.argusgate.core.llm.quota.TokenQuota;
import com.pppp.argusgate.core.registry.ServiceDirectory;
import com.pppp.argusgate.core.registry.ServiceSubscriptionCoordinator;
import com.pppp.argusgate.model.auth.ApiKeyIdentity;
import com.pppp.argusgate.core.observability.MetricLabels;
import com.pppp.argusgate.model.route.Route;
import com.pppp.argusgate.model.route.LlmModel;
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
    private final AccessLogBuffer logs;
    private final TokenQuota tokenQuota;

    ConsoleEndpoint(ConsoleMetricsSampler metrics, GatewayConfigStore configs, ServiceDirectory directory,
                    ServiceSubscriptionCoordinator discovery, AccessLogBuffer logs, TokenQuota tokenQuota) {
        this.metrics = metrics;
        this.configs = configs;
        this.directory = directory;
        this.discovery = discovery;
        this.logs = logs;
        this.tokenQuota = tokenQuota;
    }

    @ReadOperation
    public WebEndpointResponse<?> read(@Selector String resource,
                                       @Nullable String window,
                                       @Nullable Integer page,
                                       @Nullable Integer size,
                                       @Nullable String traceId,
                                       @Nullable String routeId,
                                       @Nullable String status,
                                       @Nullable String from,
                                       @Nullable String to,
                                       @Nullable String model,
                                       @Nullable String keyHash) {
        return switch (resource) {
            case "metrics" -> metrics(window == null ? "5m" : window, routeId);
            case "instances" -> instances(page == null ? 1 : page, size == null ? 50 : size);
            case "logs" -> logs(traceId, routeId, status, from, to,
                    page == null ? 1 : page, size == null ? AccessLogBuffer.DEFAULT_PAGE_SIZE : size);
            case "llm-quota" -> llmQuota(routeId, model, keyHash);
            default -> new WebEndpointResponse<>(404);
        };
    }

    private WebEndpointResponse<?> metrics(String window, String routeId) {
        var ids = configs.current().routes().routes().stream().map(Route::routeId).toList();
        var frequency = ids.stream().collect(Collectors.groupingBy(
                MetricLabels::route, Collectors.counting()));
        var selectable = ids.stream().filter(id -> {
            String label = MetricLabels.route(id);
            return !label.equals("unmatched") && frequency.get(label) == 1;
        }).sorted().toList();
        if (routeId != null && !selectable.contains(routeId)) {
            return new WebEndpointResponse<>(400);
        }
        try {
            return new WebEndpointResponse<>(metrics.snapshot(window, routeId, selectable));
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

    private WebEndpointResponse<?> logs(@Nullable String traceId, @Nullable String routeId,
                                        @Nullable String status, @Nullable String from, @Nullable String to,
                                        int page, int size) {
        if (logs == null) {
            return new WebEndpointResponse<>(503);
        }
        try {
            Instant fromInstant = parseInstant(from);
            Instant toInstant = parseInstant(to);
            AccessLogBuffer.Query query = new AccessLogBuffer.Query(
                    traceId, routeId, status, fromInstant, toInstant, page, size);
            return new WebEndpointResponse<>(logs.query(query));
        } catch (IllegalArgumentException invalid) {
            return new WebEndpointResponse<>(400);
        }
    }

    private WebEndpointResponse<?> llmQuota(@Nullable String routeId, @Nullable String model,
                                            @Nullable String keyHash) {
        if (isBlank(routeId) || isBlank(model) || keyHash == null || !keyHash.matches("[0-9a-f]{64}")) {
            return new WebEndpointResponse<>(400);
        }
        if (tokenQuota == null) {
            return new WebEndpointResponse<>(503);
        }
        GatewayConfigSnapshot snapshot = configs.current();
        LlmModel configured = ConsoleLlmQuotaSnapshot.findModel(snapshot, routeId, model);
        Optional<ApiKeyIdentity> identity = snapshot.authenticator().findIdentityByKeyHash(keyHash);
        if (configured == null || identity.isEmpty()) {
            return new WebEndpointResponse<>(404);
        }
        try {
            return new WebEndpointResponse<>(ConsoleLlmQuotaSnapshot.read(
                    snapshot, tokenQuota, routeId, model, keyHash, configured, identity.get()));
        } catch (Exception unavailable) {
            return new WebEndpointResponse<>(503);
        }
    }

    private static Instant parseInstant(@Nullable String value) {
        if (isBlank(value)) {
            return null;
        }
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException invalid) {
            throw new IllegalArgumentException("invalid timestamp");
        }
    }

    private static boolean isBlank(@Nullable String value) {
        return value == null || value.isBlank();
    }
}
