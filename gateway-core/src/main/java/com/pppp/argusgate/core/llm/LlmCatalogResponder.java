package com.pppp.argusgate.core.llm;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import com.fasterxml.jackson.core.JsonEncoding;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonGenerator;
import com.pppp.argusgate.core.error.GatewayErrorCode;
import com.pppp.argusgate.core.error.GatewayException;
import com.pppp.argusgate.core.request.GatewayRequest;
import com.pppp.argusgate.core.request.GatewayResponse;
import com.pppp.argusgate.core.request.RequestContext;
import com.pppp.argusgate.core.resilience.CircuitBreakerRegistry;
import com.pppp.argusgate.core.resilience.CircuitState;
import com.pppp.argusgate.model.route.LlmModel;
import com.pppp.argusgate.model.route.Route;
import com.pppp.argusgate.model.route.UpstreamTarget;

/**
 * Lock-free responder for {@code GET /v1/models}. Computes the caller's authorized logical model
 * catalog solely from the pinned {@link com.pppp.argusgate.core.config.GatewayConfigSnapshot} and
 * in-memory circuit-breaker health without making upstream network calls.
 */
public final class LlmCatalogResponder {

    private static final JsonFactory FACTORY = new JsonFactory();
    private final CircuitBreakerRegistry circuits;

    public LlmCatalogResponder(CircuitBreakerRegistry circuits) {
        this.circuits = circuits;
    }

    public CompletableFuture<GatewayResponse> respond(RequestContext context) {
        GatewayRequest request = context.request();
        if (!"GET".equals(request.method()) || request.target().getRawQuery() != null
                || request.target().getRawFragment() != null) {
            throw new GatewayException(GatewayErrorCode.BAD_REQUEST);
        }
        Set<String> allowedRoutes = context.allowedRoutes();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (JsonGenerator generator = FACTORY.createGenerator(output, JsonEncoding.UTF8)) {
            generator.writeStartObject();
            generator.writeStringField("object", "list");
            generator.writeArrayFieldStart("data");
            List<Route> routes = context.snapshot().routes().routes().stream()
                    .sorted(Comparator.comparing(Route::routeId))
                    .toList();
            for (Route route : routes) {
                if (!(route.target() instanceof UpstreamTarget.Llm llm)
                        || !allowedRoutes.contains(route.routeId())) {
                    continue;
                }
                String status = healthStatus(route.routeId());
                for (LlmModel model : llm.models().stream()
                        .sorted(Comparator.comparing(LlmModel::name))
                        .toList()) {
                    writeModel(generator, model, status);
                }
            }
            generator.writeEndArray();
            generator.writeEndObject();
        } catch (IOException exception) {
            throw new GatewayException(GatewayErrorCode.INTERNAL_ERROR);
        }
        return CompletableFuture.completedFuture(new GatewayResponse(
                200,
                Map.of("Content-Type", List.of("application/json"), "Cache-Control", List.of("no-store")),
                output.toByteArray()));
    }

    private String healthStatus(String routeId) {
        CircuitState state = circuits.stateOf(routeId);
        return (state == CircuitState.OPEN || state == CircuitState.HALF_OPEN) ? "degraded" : "healthy";
    }

    private static void writeModel(JsonGenerator generator, LlmModel model, String status) throws IOException {
        generator.writeStartObject();
        generator.writeStringField("id", model.name());
        generator.writeStringField("object", "model");
        generator.writeStringField("owned_by", model.primary().provider());
        generator.writeStringField("display_name", model.effectiveDisplayName());
        generator.writeStringField("model_type", model.modelType().wireName());
        generator.writeStringField("status", status);

        LlmModel.Capabilities capabilities = model.capabilities();
        generator.writeObjectFieldStart("capabilities");
        writeStringArray(generator, "input_modalities", capabilities.inputModalities());
        writeStringArray(generator, "output_modalities", capabilities.outputModalities());
        generator.writeNumberField("context_window", capabilities.contextWindow());
        generator.writeNumberField("max_output_tokens", capabilities.effectiveMaxOutputTokens(model.quota()));
        generator.writeBooleanField("tool_calling", capabilities.toolCalling());
        writeStringArray(generator, "structured_output", capabilities.structuredOutput());
        generator.writeBooleanField("web_search", capabilities.webSearch());
        LlmModel.Thinking thinking = capabilities.thinking();
        generator.writeObjectFieldStart("thinking");
        generator.writeStringField("mode", thinking.mode().name());
        writeStringArray(generator, "supported_efforts", thinking.supportedEfforts());
        generator.writeStringField("default_effort", thinking.defaultEffort());
        generator.writeBooleanField("compatible_with_tools", thinking.compatibleWithTools());
        generator.writeEndObject();
        generator.writeEndObject();

        LlmModel.Spec spec = model.spec();
        generator.writeObjectFieldStart("spec");
        if (spec.dimension() != null) {
            generator.writeNumberField("dimension", spec.dimension());
        }
        if (spec.maxDocuments() != null) {
            generator.writeNumberField("max_documents", spec.maxDocuments());
        }
        if (!spec.sizes().isEmpty()) {
            writeStringArray(generator, "sizes", spec.sizes());
        }
        if (!spec.qualities().isEmpty()) {
            writeStringArray(generator, "qualities", spec.qualities());
        }
        if (spec.maxImages() != null) {
            generator.writeNumberField("max_images", spec.maxImages());
        }
        generator.writeEndObject();
        generator.writeEndObject();
    }

    private static void writeStringArray(JsonGenerator generator, String field, List<String> values)
            throws IOException {
        generator.writeArrayFieldStart(field);
        for (String value : values) {
            generator.writeString(value);
        }
        generator.writeEndArray();
    }
}
