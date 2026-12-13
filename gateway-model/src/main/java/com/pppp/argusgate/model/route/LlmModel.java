package com.pppp.argusgate.model.route;

import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/** A public model name and its deployment references. No provider settings or credentials. */
public record LlmModel(String name, Deployment primary, Deployment fallback, Quota quota, Failover failover) {

    private static final Pattern PROVIDER_ID = Pattern.compile("[A-Za-z0-9._-]{1,128}");

    public LlmModel {
        if (!GrayPolicy.validServiceVersion(name)) {
            throw new InvalidField("name");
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
        if (failover == null) {
            failover = new Failover(false, List.of());
        }
        if (failover.enabled() && fallback == null) {
            throw new InvalidField("failover.enabled");
        }
    }

    public static boolean validProviderId(String value) {
        return value != null && PROVIDER_ID.matcher(value).matches();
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

    public record Quota(Dimension dimension, Window window, long tokenLimit, int maxOutputTokens) {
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
            if (maxOutputTokens <= 0) {
                throw new InvalidField("max-output-tokens");
            }
        }

        /** Require exact enum spelling at both configuration boundaries. */
        public static Quota parse(String dimension, String window, long tokenLimit, int maxOutputTokens) {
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
