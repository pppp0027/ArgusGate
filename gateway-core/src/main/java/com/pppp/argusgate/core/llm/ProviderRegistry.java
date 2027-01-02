package com.pppp.argusgate.core.llm;

import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.Set;

import com.pppp.argusgate.core.llm.transport.ProviderClient;
import com.pppp.argusgate.model.route.LlmModel;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/** Fixed deployment settings. No value from this object belongs in a route snapshot. */
@ConfigurationProperties(prefix = "argusgate.llm", ignoreUnknownFields = false)
public record ProviderRegistry(boolean enabled, Map<String, Provider> providers) {

    public static final int MIN_RESPONSE_BYTES = 65_536;
    public static final int MAX_CONFIGURABLE_RESPONSE_BYTES = 33_554_432;

    public ProviderRegistry {
        providers = enabled && providers != null ? Map.copyOf(providers) : Map.of();
        if (enabled && providers.isEmpty()) {
            throw new IllegalArgumentException("argusgate.llm.providers must not be empty");
        }
        providers.forEach((id, provider) -> {
            if (!LlmModel.validProviderId(id)) {
                throw new IllegalArgumentException("invalid argusgate.llm provider id");
            }
            provider.validate();
        });
    }

    public Set<String> ids() { return providers.keySet(); }

    public Provider provider(LlmModel.Deployment deployment) {
        return providers.get(deployment.provider());
    }

    public enum ProviderDialect {
        OPENAI,
        DEEPSEEK,
        DASHSCOPE,
        OPENROUTER,
        OLLAMA,
        VLLM
    }

    public enum LlmEndpointKind {
        CHAT("chat", "/v1/chat/completions"),
        EMBEDDING("embedding", "/v1/embeddings"),
        RERANK("rerank", "/v1/rerank"),
        IMAGE_GEN("image_gen", "/v1/images/generations");

        private final String tagValue;
        private final String defaultPath;

        LlmEndpointKind(String tagValue, String defaultPath) {
            this.tagValue = tagValue;
            this.defaultPath = defaultPath;
        }

        public String tagValue() { return tagValue; }
        public String defaultPath() { return defaultPath; }
    }

    public record ThinkingBudgets(int low, int medium, int high) {
        public static final ThinkingBudgets DEFAULT = new ThinkingBudgets(1024, 4096, 16384);
        public static final int MAX_BUDGET = 1_000_000;

        void validate() {
            if (low <= 0 || low > medium || medium > high || high > MAX_BUDGET) {
                throw new IllegalArgumentException("invalid llm provider thinking-budgets");
            }
        }

        public int forEffort(String effort) {
            return switch (effort) {
                case "low" -> low;
                case "medium" -> medium;
                case "high" -> high;
                default -> throw new IllegalArgumentException("unsupported thinking effort");
            };
        }
    }

    public record EndpointPaths(String chat, String embeddings, String rerank, String images) {
        public static final EndpointPaths EMPTY = new EndpointPaths(null, null, null, null);

        void validate() {
            validatePath(chat);
            validatePath(embeddings);
            validatePath(rerank);
            validatePath(images);
        }

        String pathFor(LlmEndpointKind kind) {
            return switch (kind) {
                case CHAT -> chat;
                case EMBEDDING -> embeddings;
                case RERANK -> rerank;
                case IMAGE_GEN -> images;
            };
        }

        private static void validatePath(String path) {
            if (path == null) {
                return;
            }
            if (!path.startsWith("/") || path.startsWith("//")
                    || path.contains("?") || path.contains("#") || path.contains("..")
                    || path.chars().anyMatch(ch -> Character.isWhitespace(ch) || Character.isISOControl(ch))) {
                throw new IllegalArgumentException("invalid llm provider endpoint-paths");
            }
            try {
                URI uri = URI.create(path);
                if (!uri.normalize().equals(uri)) {
                    throw new IllegalArgumentException("invalid llm provider endpoint-paths");
                }
            } catch (IllegalArgumentException invalid) {
                throw new IllegalArgumentException("invalid llm provider endpoint-paths");
            }
        }
    }

    public record Provider(
            String baseUrl,
            String apiKey,
            Duration connectTimeout,
            Duration firstByteTimeout,
            Duration idleTimeout,
            Duration maxDuration,
            Long inputPriceMicrounitsPerMillion,
            Long outputPriceMicrounitsPerMillion,
            ProviderDialect dialect,
            ThinkingBudgets thinkingBudgets,
            EndpointPaths endpointPaths,
            Long imagePriceMicrounitsPerImage,
            Long rerankPriceMicrounitsPerCall,
            Integer maxResponseBytes,
            Boolean supportsReasoningHistory) {

        private static final String DASHSCOPE_RERANK_PATH = "/api/v1/services/rerank/text-rerank/text-rerank";

        @ConstructorBinding
        public Provider {
            dialect = dialect == null ? ProviderDialect.OPENAI : dialect;
            thinkingBudgets = thinkingBudgets == null ? ThinkingBudgets.DEFAULT : thinkingBudgets;
            endpointPaths = endpointPaths == null ? EndpointPaths.EMPTY : endpointPaths;
            imagePriceMicrounitsPerImage = imagePriceMicrounitsPerImage == null ? 0L : imagePriceMicrounitsPerImage;
            rerankPriceMicrounitsPerCall = rerankPriceMicrounitsPerCall == null ? 0L : rerankPriceMicrounitsPerCall;
            maxResponseBytes = maxResponseBytes == null ? ProviderClient.MAX_RESPONSE_BYTES : maxResponseBytes;
        }

        public Provider(String baseUrl, String apiKey, Duration connectTimeout, Duration firstByteTimeout,
                        Duration idleTimeout, Duration maxDuration,
                        Long inputPriceMicrounitsPerMillion, Long outputPriceMicrounitsPerMillion) {
            this(baseUrl, apiKey, connectTimeout, firstByteTimeout, idleTimeout, maxDuration,
                    inputPriceMicrounitsPerMillion, outputPriceMicrounitsPerMillion,
                    ProviderDialect.OPENAI, ThinkingBudgets.DEFAULT, EndpointPaths.EMPTY,
                    0L, 0L, ProviderClient.MAX_RESPONSE_BYTES, null);
        }

        public boolean effectiveSupportsReasoningHistory() {
            return supportsReasoningHistory != null ? supportsReasoningHistory : dialect != ProviderDialect.OPENAI;
        }

        private void validate() {
            if (apiKey == null || apiKey.isBlank() || apiKey.contains("${")
                    || apiKey.chars().anyMatch(c -> c < 33 || c > 126)) {
                throw new IllegalArgumentException("invalid llm provider api-key");
            }
            try {
                URI uri = URI.create(baseUrl);
                if (uri.getHost() == null || uri.getRawUserInfo() != null || uri.getRawQuery() != null
                        || uri.getRawFragment() != null || uri.getPort() > 65535 || uri.getPort() == 0
                        || !("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                        || !uri.normalize().equals(uri)) {
                    throw new IllegalArgumentException();
                }
            } catch (IllegalArgumentException | NullPointerException invalid) {
                throw new IllegalArgumentException("invalid llm provider base-url");
            }
            checkDuration(connectTimeout);
            checkDuration(firstByteTimeout);
            checkDuration(idleTimeout);
            checkDuration(maxDuration);
            if (inputPriceMicrounitsPerMillion == null || inputPriceMicrounitsPerMillion < 0
                    || outputPriceMicrounitsPerMillion == null || outputPriceMicrounitsPerMillion < 0
                    || imagePriceMicrounitsPerImage < 0 || rerankPriceMicrounitsPerCall < 0) {
                throw new IllegalArgumentException("llm provider prices must be non-negative integers");
            }
            if (maxResponseBytes < MIN_RESPONSE_BYTES || maxResponseBytes > MAX_CONFIGURABLE_RESPONSE_BYTES) {
                throw new IllegalArgumentException("invalid llm provider max-response-bytes");
            }
            thinkingBudgets.validate();
            endpointPaths.validate();
        }

        private static void checkDuration(Duration duration) {
            if (duration == null || duration.compareTo(Duration.ofMillis(1)) < 0
                    || duration.compareTo(Duration.ofHours(1)) > 0) {
                throw new IllegalArgumentException("llm provider durations must be between 1ms and 1h");
            }
        }

        public URI endpoint() {
            return endpoint(LlmEndpointKind.CHAT);
        }

        public URI endpoint(LlmEndpointKind kind) {
            String relative = endpointPaths.pathFor(kind);
            if (relative == null) {
                relative = (kind == LlmEndpointKind.RERANK && dialect == ProviderDialect.DASHSCOPE)
                        ? DASHSCOPE_RERANK_PATH : kind.defaultPath();
            }
            String normalizedBase = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
            if (normalizedBase.endsWith("/v1") && relative.startsWith("/v1/")) {
                relative = relative.substring(3);
            }
            return URI.create(normalizedBase + relative);
        }

        @Override public String toString() { return "Provider[redacted]"; }
    }
}
