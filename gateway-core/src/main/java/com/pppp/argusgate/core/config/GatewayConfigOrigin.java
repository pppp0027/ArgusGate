package com.pppp.argusgate.core.config;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

import com.pppp.argusgate.model.config.GatewayConfigCandidate;
import com.pppp.argusgate.model.config.GatewayConfigJsonCodec;
import com.pppp.argusgate.model.route.UpstreamTarget;

/** A content identity, independent of the process-local publication version. */
public record GatewayConfigOrigin(String source, String revision) {

    public GatewayConfigOrigin {
        if (!("STATIC".equals(source) || "NACOS".equals(source))
                || revision == null || !revision.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("config origin must contain a supported source and SHA-256 revision");
        }
    }

    public static GatewayConfigOrigin nacos(String content) {
        return new GatewayConfigOrigin("NACOS", digest(content));
    }

    public static String digest(String content) {
        return HexFormat.of().formatHex(sha256().digest(content.getBytes(StandardCharsets.UTF_8)));
    }

    public static GatewayConfigOrigin staticConfig(GatewayConfigCandidate candidate) {
        if (candidate.routes().stream().anyMatch(route -> route.target() instanceof UpstreamTarget.Llm
                || route.target() instanceof UpstreamTarget.LlmCatalog)) {
            return new GatewayConfigOrigin("STATIC", digest(new GatewayConfigJsonCodec().write(candidate)));
        }
        MessageDigest digest = sha256();
        field(digest, "argusgate-static-v1");
        field(digest, Integer.toString(candidate.routes().size()));
        for (var route : candidate.routes()) {
            field(digest, route.routeId());
            field(digest, route.pathPattern());
            field(digest, Integer.toString(route.methods().size()));
            route.methods().stream().sorted().forEach(value -> field(digest, value));
            if (route.target() instanceof com.pppp.argusgate.model.route.UpstreamTarget.Dubbo dubbo) {
                field(digest, "dubbo:target");
                field(digest, dubbo.serviceName());
                field(digest, dubbo.interfaceName());
                field(digest, dubbo.method());
                field(digest, Integer.toString(dubbo.parameterTypes().size()));
                dubbo.parameterTypes().forEach(value -> field(digest, value));
                field(digest, dubbo.group());
                field(digest, dubbo.version());
                field(digest, Boolean.toString(dubbo.idempotent()));
            } else {
                field(digest, route.upstreamUri().toASCIIString());
            }
            field(digest, Integer.toString(route.stripPrefix()));
            if (route.maxRequestSizeBytes() != null) {
                field(digest, "max-request-size-bytes:" + route.maxRequestSizeBytes());
            }
            field(digest, route.authPolicy().name());
            var rateLimit = route.rateLimitPolicy();
            if (rateLimit == null) {
                field(digest, "rate-limit:none");
            } else {
                field(digest, "rate-limit:present");
                field(digest, Integer.toString(rateLimit.capacity()));
                field(digest, Integer.toString(rateLimit.refillTokens()));
                field(digest, rateLimit.refillPeriod().toString());
                field(digest, rateLimit.dimension().name());
            }
            var resilience = route.resiliencePolicy();
            if (resilience == null) {
                field(digest, "resilience:none");
            } else {
                field(digest, "resilience:present");
                field(digest, resilience.timeout() == null ? "timeout:none"
                        : "timeout:" + resilience.timeout());
                var retry = resilience.retry();
                if (retry == null) {
                    field(digest, "retry:none");
                } else {
                    field(digest, "retry:present");
                    field(digest, Integer.toString(retry.maxAttempts()));
                    field(digest, retry.initialBackoff().toString());
                    field(digest, retry.maxBackoff().toString());
                }
                var circuit = resilience.circuitBreaker();
                if (circuit == null) {
                    field(digest, "circuit-breaker:none");
                } else {
                    field(digest, "circuit-breaker:present");
                    field(digest, Integer.toString(circuit.slidingWindowSize()));
                    field(digest, Integer.toString(circuit.minimumCalls()));
                    field(digest, Integer.toString(circuit.failureRateThreshold()));
                    field(digest, circuit.waitDurationInOpenState().toString());
                    field(digest, Integer.toString(circuit.permittedCallsInHalfOpen()));
                }
            }
            var gray = route.grayPolicy();
            if (gray != null) {
                field(digest, "gray:present");
                field(digest, gray.baselineVersion());
                field(digest, gray.candidateVersion());
                field(digest, Integer.toString(gray.candidateBasisPoints()));
                field(digest, gray.key().name());
                field(digest, gray.headerName() == null ? "" : gray.headerName());
                field(digest, gray.fallback().name());
            }
        }
        field(digest, Integer.toString(candidate.apiKeys().size()));
        for (var key : candidate.apiKeys()) {
            field(digest, key.keyId());
            field(digest, key.owner());
            field(digest, key.keyHash());
            field(digest, key.status().name());
            field(digest, key.expiresAt() == null ? "" : key.expiresAt().toString());
            field(digest, Integer.toString(key.allowedRoutes().size()));
            key.allowedRoutes().stream().sorted().forEach(value -> field(digest, value));
        }
        return new GatewayConfigOrigin("STATIC", HexFormat.of().formatHex(digest.digest()));
    }

    private static void field(MessageDigest digest, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
        digest.update(bytes);
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is required by Java 17");
        }
    }

    @Override
    public String toString() {
        return source + ":" + revision.substring(0, 12);
    }
}
