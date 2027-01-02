package com.pppp.argusgate.core.llm;

import java.util.Map;
import java.util.concurrent.CompletableFuture;

import com.pppp.argusgate.core.error.GatewayErrorCode;
import com.pppp.argusgate.core.error.GatewayException;
import com.pppp.argusgate.core.request.GatewayResponse;
import com.pppp.argusgate.core.request.RequestContext;
import com.pppp.argusgate.model.route.Route;
import com.pppp.argusgate.model.route.UpstreamTarget;

/** Thin terminal dispatcher routing LLM catalog and inference endpoints to their dedicated handlers. */
final class LlmDispatcher {

    private final LlmCatalogResponder catalogResponder;
    private final LlmExecutionSupport executionSupport;
    private final Map<String, LlmOperation> operationsByPath;

    LlmDispatcher(LlmCatalogResponder catalogResponder, LlmExecutionSupport executionSupport,
                  Map<String, LlmOperation> operationsByPath) {
        this.catalogResponder = catalogResponder;
        this.executionSupport = executionSupport;
        this.operationsByPath = Map.copyOf(operationsByPath);
    }

    CompletableFuture<GatewayResponse> dispatch(RequestContext context) {
        Route route = context.routeMatch().route();
        if (route.target() instanceof UpstreamTarget.LlmCatalog) {
            return catalogResponder.respond(context);
        }
        LlmOperation operation = operationsByPath.get(route.pathPattern());
        if (operation == null) {
            throw new GatewayException(GatewayErrorCode.ROUTE_NOT_FOUND);
        }
        return executionSupport.execute(context, operation);
    }
}
