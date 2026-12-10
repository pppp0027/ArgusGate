package com.pppp.argusgate.core.invoker;

import java.net.URI;
import java.net.URISyntaxException;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;

import com.pppp.argusgate.core.registry.InstanceSelection;
import com.pppp.argusgate.core.registry.ServiceDirectory;
import com.pppp.argusgate.core.registry.UpstreamInstance;
import com.pppp.argusgate.core.request.RequestContext;
import com.pppp.argusgate.model.route.Route;
import com.pppp.argusgate.model.route.UpstreamTarget;

/** Resolves static targets and discovery instances into one attempt's base URI. */
public final class UpstreamTargetResolver {

    private final ServiceDirectory directory;

    public UpstreamTargetResolver(ServiceDirectory directory) {
        this.directory = directory;
    }

    /**
     * Resolves one attempt. A service route returns empty when no untried non-ejected instance is
     * available; the orchestrator decides whether that is an initial 503 or a retry stop.
     */
    public Optional<ResolvedTarget> resolveForAttempt(Route route, RequestContext context,
                                                       Set<String> excludedInstanceIds, Instant now) {
        return resolveForAttempt(route, context, excludedInstanceIds, now, true);
    }

    public Optional<ResolvedTarget> resolveForAttempt(Route route, RequestContext context,
                                                       Set<String> excludedInstanceIds, Instant now,
                                                       boolean allowProbe) {
        if (route.target() instanceof UpstreamTarget.Static target) {
            return Optional.of(new ResolvedTarget(target.uri(), null, null));
        }
        boolean dubbo = route.target() instanceof UpstreamTarget.Dubbo;
        String serviceName = dubbo ? ((UpstreamTarget.Dubbo) route.target()).serviceName()
                : ((UpstreamTarget.Service) route.target()).serviceName();
        context.upstreamService(serviceName);
        Optional<InstanceSelection> selected = directory == null ? Optional.empty()
                : directory.selectForAttempt(serviceName, excludedInstanceIds, now, allowProbe,
                        instance -> dubbo ? "dubbo".equals(instance.scheme())
                                : "http".equals(instance.scheme()) || "https".equals(instance.scheme()));
        if (selected.isEmpty()) {
            return Optional.empty();
        }
        InstanceSelection selection = selected.get();
        UpstreamInstance instance = selection.instance();
        try {
            // The instance is written to the access log by the orchestrator only after the call
            // has actually been dispatched.
            URI base = dubbo ? null : origin(instance, ((UpstreamTarget.Service) route.target()).rawBasePath());
            return Optional.of(new ResolvedTarget(base, instance, selection));
        } catch (URISyntaxException | IllegalArgumentException exception) {
            directory.releaseAttempt(selection);
            return Optional.empty();
        }
    }

    private static URI origin(UpstreamInstance instance, String path) throws URISyntaxException {
        // Build the origin through the component constructor, then append the already-encoded
        // raw path so '%' escapes are not quoted a second time.
        URI origin = new URI(instance.scheme(), null, instance.host(), instance.port(),
                null, null, null);
        return URI.create(origin.toASCIIString() + path);
    }
}
