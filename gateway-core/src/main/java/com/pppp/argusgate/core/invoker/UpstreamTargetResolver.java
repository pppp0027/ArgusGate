package com.pppp.argusgate.core.invoker;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Optional;

import com.pppp.argusgate.core.error.GatewayErrorCode;
import com.pppp.argusgate.core.error.GatewayException;
import com.pppp.argusgate.core.registry.ServiceDirectory;
import com.pppp.argusgate.core.registry.UpstreamInstance;
import com.pppp.argusgate.core.request.RequestContext;
import com.pppp.argusgate.model.route.Route;
import com.pppp.argusgate.model.route.UpstreamTarget;

/** Resolves one route target once per request; a selected instance is never replaced. */
public final class UpstreamTargetResolver {

    private final ServiceDirectory directory;

    public UpstreamTargetResolver(ServiceDirectory directory) {
        this.directory = directory;
    }

    public URI resolve(Route route, RequestContext context) {
        if (route.target() instanceof UpstreamTarget.Static target) {
            return target.uri();
        }
        UpstreamTarget.Service target = (UpstreamTarget.Service) route.target();
        context.upstreamService(target.serviceName());
        Optional<UpstreamInstance> selected = directory == null
                ? Optional.empty() : directory.select(target.serviceName());
        if (selected.isEmpty()) {
            throw new GatewayException(GatewayErrorCode.SERVICE_UNAVAILABLE);
        }
        UpstreamInstance instance = selected.get();
        context.upstreamInstance(instance.instanceId());
        String path = target.rawBasePath();
        try {
            // Build the origin through the component constructor, then append the already-encoded
            // raw path so '%' escapes are not quoted a second time.
            URI origin = new URI(instance.scheme(), null, instance.host(), instance.port(),
                    null, null, null);
            return URI.create(origin.toASCIIString() + path);
        } catch (URISyntaxException | IllegalArgumentException exception) {
            throw new GatewayException(GatewayErrorCode.SERVICE_UNAVAILABLE);
        }
    }
}
