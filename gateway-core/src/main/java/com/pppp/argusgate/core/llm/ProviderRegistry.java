package com.pppp.argusgate.core.llm;

import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.Set;

import com.pppp.argusgate.model.route.LlmModel;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Fixed deployment settings. No value from this object belongs in a route snapshot. */
@ConfigurationProperties(prefix = "argusgate.llm", ignoreUnknownFields = false)
public record ProviderRegistry(boolean enabled, Map<String, Provider> providers) {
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

    public record Provider(String baseUrl, String apiKey, Duration connectTimeout, Duration firstByteTimeout,
                           Duration idleTimeout, Duration maxDuration,
                           Long inputPriceMicrounitsPerMillion, Long outputPriceMicrounitsPerMillion) {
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
                    || outputPriceMicrounitsPerMillion == null || outputPriceMicrounitsPerMillion < 0) {
                throw new IllegalArgumentException("llm provider prices must be non-negative integers");
            }
        }

        private static void checkDuration(Duration duration) {
            if (duration == null || duration.compareTo(Duration.ofMillis(1)) < 0
                    || duration.compareTo(Duration.ofHours(1)) > 0) {
                throw new IllegalArgumentException("llm provider durations must be between 1ms and 1h");
            }
        }

        public URI endpoint() {
            return URI.create(baseUrl + (baseUrl.endsWith("/") ? "" : "/") + "v1/chat/completions");
        }

        @Override public String toString() { return "Provider[redacted]"; }
    }
}
