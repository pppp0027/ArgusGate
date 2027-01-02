package com.pppp.argusgate.model.route;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/** A public model name, capability contract and deployment references. No provider settings or credentials. */
public record LlmModel(String name, String displayName, ModelType modelType, Deployment primary,
                       Deployment fallback, Quota quota, Failover failover,
                       Capabilities capabilities, Spec spec) {

    private static final Pattern PROVIDER_ID = Pattern.compile("[A-Za-z0-9._-]{1,128}");

    public LlmModel(String name, Deployment primary, Deployment fallback, Quota quota, Failover failover) {
        this(name, null, ModelType.CHAT, primary, fallback, quota, failover, null, null);
    }

    public LlmModel {
        if (!GrayPolicy.validServiceVersion(name)) {
            throw new InvalidField("name");
        }
        if (displayName != null) {
            if (displayName.isBlank() || displayName.length() > 128
                    || displayName.chars().anyMatch(ch -> ch < 0x20 || ch == 0x7f || Character.isISOControl(ch))) {
                throw new InvalidField("display-name");
            }
            if (displayName.equals(name)) {
                displayName = null;
            }
        }
        if (modelType == null) {
            modelType = ModelType.CHAT;
        }
        if (primary == null) {
            throw new InvalidField("primary");
        }
        if (primary.equals(fallback)) {
            throw new InvalidField("fallback");
        }
        if (quota == null) {
            throw new InvalidField("quota");
        }
        if (modelType == ModelType.CHAT && quota.maxOutputTokens() == null) {
            throw new InvalidField("quota.max-output-tokens");
        }
        if (failover == null) {
            failover = new Failover(false, List.of());
        }
        if (failover.enabled() && fallback == null) {
            throw new InvalidField("failover.enabled");
        }
        if (capabilities == null) {
            capabilities = Capabilities.defaultFor(modelType);
        }
        if (spec == null) {
            spec = Spec.EMPTY;
        }
        spec.validateFor(modelType);
    }

    public String effectiveDisplayName() {
        return displayName != null ? displayName : name;
    }

    public static boolean validProviderId(String value) {
        return value != null && PROVIDER_ID.matcher(value).matches();
    }

    public enum ModelType {
        CHAT("chat"),
        EMBEDDING("embedding"),
        RERANK("rerank"),
        IMAGE_GEN("image_gen");

        private final String wireName;

        ModelType(String wireName) {
            this.wireName = wireName;
        }

        public String wireName() {
            return wireName;
        }

        public static ModelType parse(String value) {
            if (value == null) {
                throw new InvalidField("model-type");
            }
            for (ModelType type : values()) {
                if (type.wireName.equals(value)) {
                    return type;
                }
            }
            throw new InvalidField("model-type");
        }
    }

    public enum ThinkingMode {
        NONE,
        OPTIONAL,
        ALWAYS_ON;

        public static ThinkingMode parse(String value) {
            if (value == null) {
                throw new InvalidField("mode");
            }
            try {
                return ThinkingMode.valueOf(value);
            } catch (IllegalArgumentException exception) {
                throw new InvalidField("mode");
            }
        }
    }

    public record Thinking(ThinkingMode mode, List<String> supportedEfforts, String defaultEffort,
                           boolean compatibleWithTools) {
        private static final List<String> EFFORT_ORDER = List.of("low", "medium", "high");
        private static final Set<String> VALID_EFFORTS = Set.of("low", "medium", "high");
        private static final Set<String> VALID_DEFAULT_EFFORTS = Set.of("none", "low", "medium", "high");
        public static final Thinking NONE = new Thinking(ThinkingMode.NONE, List.of(), "none", true);

        public Thinking {
            if (mode == null) {
                mode = ThinkingMode.NONE;
            }
            Set<String> seen = new HashSet<>();
            if (supportedEfforts != null) {
                for (int i = 0; i < supportedEfforts.size(); i++) {
                    String effort = supportedEfforts.get(i);
                    if (effort == null || !VALID_EFFORTS.contains(effort) || !seen.add(effort)) {
                        throw new InvalidField("supported-efforts[" + i + "]");
                    }
                }
            }
            List<String> normalized = new ArrayList<>();
            for (String candidate : EFFORT_ORDER) {
                if (seen.contains(candidate)) {
                    normalized.add(candidate);
                }
            }
            supportedEfforts = List.copyOf(normalized);
            if (defaultEffort == null) {
                defaultEffort = "none";
            }
            if (!VALID_DEFAULT_EFFORTS.contains(defaultEffort)) {
                throw new InvalidField("default-effort");
            }
            switch (mode) {
                case NONE -> {
                    if (!supportedEfforts.isEmpty()) {
                        throw new InvalidField("supported-efforts");
                    }
                    if (!"none".equals(defaultEffort)) {
                        throw new InvalidField("default-effort");
                    }
                }
                case ALWAYS_ON -> {
                    if (supportedEfforts.isEmpty()) {
                        throw new InvalidField("supported-efforts");
                    }
                    if (!supportedEfforts.contains(defaultEffort)) {
                        throw new InvalidField("default-effort");
                    }
                }
                case OPTIONAL -> {
                    if (supportedEfforts.isEmpty()) {
                        throw new InvalidField("supported-efforts");
                    }
                    if (!"none".equals(defaultEffort) && !supportedEfforts.contains(defaultEffort)) {
                        throw new InvalidField("default-effort");
                    }
                }
            }
        }
    }

    public record Capabilities(List<String> inputModalities, List<String> outputModalities,
                               int contextWindow, Integer maxOutputTokens, boolean toolCalling,
                               List<String> structuredOutput, boolean webSearch, Thinking thinking) {
        private static final List<String> MODALITY_ORDER = List.of("text", "image");
        private static final Set<String> VALID_MODALITIES = Set.of("text", "image");
        private static final List<String> STRUCTURED_ORDER = List.of("json_object", "json_schema");
        private static final Set<String> VALID_STRUCTURED = Set.of("json_object", "json_schema");

        public Capabilities {
            inputModalities = normalizeOrderedSet(inputModalities, List.of("text"), VALID_MODALITIES,
                    MODALITY_ORDER, "input-modalities", true);
            outputModalities = normalizeOrderedSet(outputModalities, List.of("text"), VALID_MODALITIES,
                    MODALITY_ORDER, "output-modalities", true);
            if (contextWindow < 0) {
                throw new InvalidField("context-window");
            }
            if (maxOutputTokens != null && maxOutputTokens < 0) {
                throw new InvalidField("max-output-tokens");
            }
            structuredOutput = normalizeOrderedSet(structuredOutput, List.of(), VALID_STRUCTURED,
                    STRUCTURED_ORDER, "structured-output", false);
            if (thinking == null) {
                thinking = Thinking.NONE;
            }
        }

        public static Capabilities defaultFor(ModelType modelType) {
            List<String> outputs = modelType == ModelType.IMAGE_GEN ? List.of("image") : List.of("text");
            return new Capabilities(List.of("text"), outputs, 0, null, false, List.of(), false, Thinking.NONE);
        }

        public boolean supportsImageInput() {
            return inputModalities.contains("image");
        }

        public int effectiveMaxOutputTokens(Quota quota) {
            if (maxOutputTokens != null) {
                return maxOutputTokens;
            }
            return quota != null && quota.maxOutputTokens() != null ? quota.maxOutputTokens() : 0;
        }

        private static List<String> normalizeOrderedSet(List<String> input, List<String> fallback,
                                                        Set<String> valid, List<String> order,
                                                        String field, boolean nonempty) {
            if (input == null) {
                return fallback;
            }
            if (nonempty && input.isEmpty()) {
                throw new InvalidField(field);
            }
            Set<String> seen = new HashSet<>();
            for (int i = 0; i < input.size(); i++) {
                String value = input.get(i);
                if (value == null || !valid.contains(value) || !seen.add(value)) {
                    throw new InvalidField(field + "[" + i + "]");
                }
            }
            List<String> normalized = new ArrayList<>();
            for (String candidate : order) {
                if (seen.contains(candidate)) {
                    normalized.add(candidate);
                }
            }
            return List.copyOf(normalized);
        }
    }

    public record Spec(Integer dimension, Integer maxDocuments, List<String> sizes,
                       List<String> qualities, Integer maxImages) {
        private static final Pattern SIZE_PATTERN = Pattern.compile("[0-9]{2,5}x[0-9]{2,5}");
        private static final List<String> QUALITY_ORDER = List.of("low", "medium", "high", "standard", "hd", "auto");
        private static final Set<String> VALID_QUALITIES = Set.of("low", "medium", "high", "standard", "hd", "auto");
        public static final Spec EMPTY = new Spec(null, null, List.of(), List.of(), null);

        public Spec {
            if (dimension != null && (dimension <= 0 || dimension > 65536)) {
                throw new InvalidField("dimension");
            }
            if (maxDocuments != null && (maxDocuments <= 0 || maxDocuments > 1024)) {
                throw new InvalidField("max-documents");
            }
            var sortedSizes = new TreeSet<String>();
            if (sizes != null) {
                for (int i = 0; i < sizes.size(); i++) {
                    String size = sizes.get(i);
                    if (size == null || !SIZE_PATTERN.matcher(size).matches() || !sortedSizes.add(size)) {
                        throw new InvalidField("sizes[" + i + "]");
                    }
                }
            }
            sizes = List.copyOf(sortedSizes);
            Set<String> seenQualities = new HashSet<>();
            if (qualities != null) {
                for (int i = 0; i < qualities.size(); i++) {
                    String quality = qualities.get(i);
                    if (quality == null || !VALID_QUALITIES.contains(quality) || !seenQualities.add(quality)) {
                        throw new InvalidField("qualities[" + i + "]");
                    }
                }
            }
            List<String> normalizedQualities = new ArrayList<>();
            for (String candidate : QUALITY_ORDER) {
                if (seenQualities.contains(candidate)) {
                    normalizedQualities.add(candidate);
                }
            }
            qualities = List.copyOf(normalizedQualities);
            if (maxImages != null && (maxImages < 1 || maxImages > 10)) {
                throw new InvalidField("max-images");
            }
        }

        public boolean isEmpty() {
            return dimension == null && maxDocuments == null && sizes.isEmpty()
                    && qualities.isEmpty() && maxImages == null;
        }

        private void validateFor(ModelType modelType) {
            if (dimension != null && modelType != ModelType.EMBEDDING) {
                throw new InvalidField("spec.dimension");
            }
            if (maxDocuments != null && modelType != ModelType.RERANK) {
                throw new InvalidField("spec.max-documents");
            }
            if (!sizes.isEmpty() && modelType != ModelType.IMAGE_GEN) {
                throw new InvalidField("spec.sizes");
            }
            if (!qualities.isEmpty() && modelType != ModelType.IMAGE_GEN) {
                throw new InvalidField("spec.qualities");
            }
            if (maxImages != null && modelType != ModelType.IMAGE_GEN) {
                throw new InvalidField("spec.max-images");
            }
        }
    }

    public record Deployment(String provider, String model) {
        public Deployment {
            if (!validProviderId(provider)) {
                throw new InvalidField("provider");
            }
            if (!GrayPolicy.validServiceVersion(model)) {
                throw new InvalidField("model");
            }
        }
    }

    public enum Dimension { API_KEY_ID, OWNER }
    public enum Window { DAILY }

    public record Quota(Dimension dimension, Window window, long tokenLimit, Integer maxOutputTokens) {
        // Bound the admission counter well below the exact integer limit of Redis Lua numbers.
        public static final long MAX_TOKEN_LIMIT = 1_000_000_000_000L;

        public Quota {
            if (dimension == null) {
                throw new InvalidField("dimension");
            }
            if (window == null) {
                throw new InvalidField("window");
            }
            if (tokenLimit <= 0 || tokenLimit > MAX_TOKEN_LIMIT) {
                throw new InvalidField("token-limit");
            }
            if (maxOutputTokens != null && maxOutputTokens <= 0) {
                throw new InvalidField("max-output-tokens");
            }
        }

        /** Require exact enum spelling at both configuration boundaries. */
        public static Quota parse(String dimension, String window, long tokenLimit, Integer maxOutputTokens) {
            Dimension parsed;
            try {
                parsed = dimension == null ? null : Dimension.valueOf(dimension);
            } catch (IllegalArgumentException exception) {
                throw new InvalidField("dimension");
            }
            if (!Window.DAILY.name().equals(window)) {
                throw new InvalidField("window");
            }
            return new Quota(parsed, Window.DAILY, tokenLimit, maxOutputTokens);
        }
    }

    public record Failover(boolean enabled, List<Integer> statuses) {
        private static final Set<Integer> RETRYABLE = Set.of(408, 429, 500, 502, 503, 504);

        public Failover {
            var sorted = new TreeSet<Integer>();
            if (statuses != null) {
                for (int i = 0; i < statuses.size(); i++) {
                    Integer status = statuses.get(i);
                    if (status == null || !RETRYABLE.contains(status) || !sorted.add(status)) {
                        throw new InvalidField("statuses[" + i + "]");
                    }
                }
            }
            statuses = List.copyOf(sorted);
        }
    }

    /** A relative field path, never a rejected value. Adapters supply the enclosing object path. */
    public static final class InvalidField extends IllegalArgumentException {
        private final String field;

        InvalidField(String field) {
            super(field + " is invalid");
            this.field = field;
        }

        public String field() {
            return field;
        }
    }
}
