package com.pppp.argusgate.core.invoker;

import java.net.URI;
import java.net.URISyntaxException;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;

import com.pppp.argusgate.core.gray.GrayCohort;
import com.pppp.argusgate.core.gray.GrayReason;
import com.pppp.argusgate.core.registry.InstanceSelection;
import com.pppp.argusgate.core.registry.ServiceDirectory;
import com.pppp.argusgate.core.registry.UpstreamInstance;
import com.pppp.argusgate.core.request.RequestContext;
import com.pppp.argusgate.model.route.GrayFallback;
import com.pppp.argusgate.model.route.GrayPolicy;
import com.pppp.argusgate.model.route.Route;
import com.pppp.argusgate.model.route.UpstreamTarget;

/** Resolves static targets and discovery instances into one attempt's base URI. */
public final class UpstreamTargetResolver {

    private final ServiceDirectory directory;

    public UpstreamTargetResolver(ServiceDirectory directory) {
        this.directory = directory;
    }

    public UpstreamResolution resolveForAttempt(Route route, RequestContext context,
                                                 Set<String> excludedInstanceIds, Instant now) {
        return resolveForAttempt(route, context, excludedInstanceIds, now, true);
    }

    /** Selection is provisional until the transport confirms that the attempt started. */
    public UpstreamResolution resolveForAttempt(Route route, RequestContext context,
                                                 Set<String> excludedInstanceIds, Instant now,
                                                 boolean allowProbe) {
        if (route.target() instanceof UpstreamTarget.Static target) {
            return new UpstreamResolution.Selected(new ResolvedTarget(target.uri(), null, null));
        }
        boolean dubbo = route.target() instanceof UpstreamTarget.Dubbo;
        String serviceName = dubbo ? ((UpstreamTarget.Dubbo) route.target()).serviceName()
                : ((UpstreamTarget.Service) route.target()).serviceName();
        context.upstreamService(serviceName);
        GrayPolicy gray = route.grayPolicy();
        boolean candidate = gray != null && context.grayCohort() == GrayCohort.CANDIDATE && !context.grayFallback();
        String preferred = gray == null ? null : candidate ? gray.candidateVersion() : gray.baselineVersion();
        String fallback = candidate && gray.fallback() == GrayFallback.BASELINE ? gray.baselineVersion() : null;
        Optional<InstanceSelection> selected = directory == null ? Optional.empty()
                : directory.selectForAttempt(serviceName, excludedInstanceIds, now, allowProbe,
                        instance -> protocol(instance, dubbo), preferred, fallback);
        if (selected.isEmpty()) {
            // Baseline retry exhaustion preserves the last real response or error.
            if (gray == null || (!candidate && context.upstreamAttempts() > 0)) {
                return new UpstreamResolution.NoInstance();
            }
            return new UpstreamResolution.GrayUnavailable(candidate && fallback == null
                    ? candidateReason(context) : GrayReason.BASELINE_UNAVAILABLE);
        }
        InstanceSelection selection = selected.get();
        UpstreamInstance instance = selection.instance();
        try {
            URI base = dubbo ? null : origin(instance, ((UpstreamTarget.Service) route.target()).rawBasePath());
            GrayReason reason = fallback != null && instance.hasServiceVersion(fallback)
                    ? candidateReason(context) : null;
            return new UpstreamResolution.Selected(new ResolvedTarget(base, instance, selection), reason);
        } catch (URISyntaxException | IllegalArgumentException exception) {
            directory.releaseAttempt(selection);
            return new UpstreamResolution.NoInstance();
        }
    }

    private static GrayReason candidateReason(RequestContext context) {
        return context.upstreamAttempts() > 0 ? GrayReason.CANDIDATE_EXHAUSTED : GrayReason.CANDIDATE_UNAVAILABLE;
    }

    private static boolean protocol(UpstreamInstance instance, boolean dubbo) {
        return dubbo ? "dubbo".equals(instance.scheme())
                : "http".equals(instance.scheme()) || "https".equals(instance.scheme());
    }

    private static URI origin(UpstreamInstance instance, String path) throws URISyntaxException {
        // Build the origin through the component constructor, then append the already-encoded
        // raw path so '%' escapes are not quoted a second time.
        URI origin = new URI(instance.scheme(), null, instance.host(), instance.port(),
                null, null, null);
        return URI.create(origin.toASCIIString() + path);
    }
}
