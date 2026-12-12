package com.pppp.argusgate.core.observability;

/**
 * Frozen metric names and tag keys from {@code docs/observability.md}. This is a contract
 * vocabulary, not a general-purpose constants holder: a value may only change together with the
 * documented contract and the tests that pin the exported Prometheus text.
 */
public final class MetricsContract {

    private MetricsContract() {
    }

    public static final String HTTP_REQUESTS = "argusgate.http.requests";
    public static final String HTTP_REQUEST_DURATION = "argusgate.http.request.duration";
    public static final String HTTP_UPSTREAM_ATTEMPTS = "argusgate.http.upstream.attempts";
    public static final String HTTP_UPSTREAM_DURATION = "argusgate.http.upstream.duration";
    public static final String HTTP_RETRIES = "argusgate.http.retries";
    public static final String RATE_LIMIT_DECISIONS = "argusgate.rate.limit.decisions";
    public static final String GRAY_DECISIONS = "argusgate.gray.decisions";
    public static final String GRAY_OUTCOMES = "argusgate.gray.outcomes";
    public static final String CIRCUIT_STATE = "argusgate.circuit.state";
    public static final String CIRCUIT_TRANSITIONS = "argusgate.circuit.transitions";
    public static final String CIRCUIT_REJECTIONS = "argusgate.circuit.rejections";
    public static final String INSTANCE_HEALTH_EVENTS = "argusgate.instance.health.events";
    public static final String SERVICE_INSTANCES = "argusgate.service.instances";
    public static final String CONFIG_VERSION = "argusgate.config.version";
    public static final String CONFIG_ROUTES = "argusgate.config.routes";
    public static final String CONFIG_API_KEYS = "argusgate.config.api.keys";
    public static final String CONFIG_UPDATES = "argusgate.config.updates";
    public static final String CONFIG_LAST_SUCCESS_TIMESTAMP = "argusgate.config.last.success.timestamp";
    public static final String DEPENDENCY_STATE = "argusgate.dependency.state";
    public static final String DEPENDENCY_EVENTS = "argusgate.dependency.events";

    public static final class Label {

        public static final String ROUTE = "route";
        public static final String METHOD = "method";
        public static final String STATUS = "status";
        public static final String ERROR_CODE = "error_code";
        public static final String OUTCOME = "outcome";
        public static final String RESULT = "result";
        public static final String REASON = "reason";
        public static final String DIMENSION = "dimension";
        public static final String SERVICE = "service";
        public static final String STATE = "state";
        public static final String FROM_STATE = "from_state";
        public static final String TO_STATE = "to_state";
        public static final String SOURCE = "source";
        public static final String DEPENDENCY = "dependency";
        public static final String EVENT = "event";
        public static final String COHORT = "cohort";
        public static final String FALLBACK = "fallback";
        public static final String INITIAL = "initial";
        public static final String HTTP_5XX = "http_5xx";

        private Label() {
        }
    }
}
