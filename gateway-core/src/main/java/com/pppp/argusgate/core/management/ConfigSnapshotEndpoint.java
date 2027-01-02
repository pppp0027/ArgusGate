package com.pppp.argusgate.core.management;

import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.pppp.argusgate.core.config.GatewayConfigSnapshot;
import com.pppp.argusgate.core.config.GatewayConfigStore;
import com.pppp.argusgate.model.route.Route;
import com.pppp.argusgate.model.route.UpstreamTarget;
import org.springframework.boot.actuate.endpoint.annotation.Endpoint;
import org.springframework.boot.actuate.endpoint.annotation.ReadOperation;

/**
 * Read-only process view of the loaded configuration. It deliberately exposes only safe route
 * summary fields; expected configuration remains in Nacos and is never mixed with this snapshot.
 */
@Endpoint(id = "configsnapshot", enableByDefault = true)
public final class ConfigSnapshotEndpoint {

    private static final DateTimeFormatter LOADED_AT =
            DateTimeFormatter.ISO_OFFSET_DATE_TIME.withZone(ZoneId.systemDefault());

    private final GatewayConfigStore configStore;

    public ConfigSnapshotEndpoint(GatewayConfigStore configStore) {
        this.configStore = configStore;
    }

    @ReadOperation
    public Map<String, Object> snapshot() {
        GatewayConfigSnapshot snapshot = configStore.current();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("configVersion", snapshot.version());
        body.put("source", snapshot.origin().source());
        body.put("sourceRevision", snapshot.origin().revision().substring(0, 12));
        body.put("loadedAt", LOADED_AT.format(snapshot.loadedAt()));
        body.put("routeCount", snapshot.routeCount());
        body.put("apiKeyCount", snapshot.keyCount());
        List<Map<String, Object>> routes = new ArrayList<>();
        for (Route route : snapshot.routes().routes()) {
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("routeId", route.routeId());
            summary.put("authPolicy", route.authPolicy().name());
            if (route.target() instanceof UpstreamTarget.Service service) {
                summary.put("targetKind", "SERVICE");
                summary.put("serviceName", service.serviceName());
            } else if (route.target() instanceof UpstreamTarget.Dubbo dubbo) {
                summary.put("targetKind", "DUBBO");
                summary.put("serviceName", dubbo.serviceName());
                summary.put("interfaceName", dubbo.interfaceName());
                summary.put("method", dubbo.method());
            } else if (route.target() instanceof UpstreamTarget.Llm llm) {
                summary.put("targetKind", "LLM");
                summary.put("models", llm.models());
            } else if (route.target() instanceof UpstreamTarget.LlmCatalog) {
                summary.put("targetKind", "LLM_CATALOG");
            } else {
                // Static URLs are intentionally absent: the target may contain private addressing.
                summary.put("targetKind", "STATIC");
            }
            summary.put("rateLimitEnabled", route.rateLimitPolicy() != null);
            summary.put("resilienceEnabled", route.resiliencePolicy() != null);
            if (route.grayPolicy() != null) {
                var gray = route.grayPolicy();
                Map<String, Object> graySummary = new LinkedHashMap<>();
                graySummary.put("baselineVersion", gray.baselineVersion());
                graySummary.put("candidateVersion", gray.candidateVersion());
                graySummary.put("candidateBasisPoints", gray.candidateBasisPoints());
                graySummary.put("key", gray.key().name());
                graySummary.put("fallback", gray.fallback().name());
                summary.put("gray", graySummary);
            }
            routes.add(summary);
        }
        body.put("routes", routes);
        return body;
    }
}
