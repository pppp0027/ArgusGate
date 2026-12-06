package com.pppp.argusgate.core.ratelimit.redis;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/** Loads the single versioned Lua resource; no Python/Java copies of the script logic. */
public final class TokenBucketScript {

    public static final String RESOURCE = "/ratelimit/token-bucket-v1.lua";

    private final String body;

    public TokenBucketScript() {
        try (InputStream stream = TokenBucketScript.class.getResourceAsStream(RESOURCE)) {
            if (stream == null) {
                throw new IllegalStateException("missing rate limit script resource " + RESOURCE);
            }
            body = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            if (body.isBlank()) {
                throw new IllegalStateException("empty rate limit script resource " + RESOURCE);
            }
        } catch (IOException exception) {
            throw new IllegalStateException("cannot read rate limit script resource " + RESOURCE, exception);
        }
    }

    public String body() {
        return body;
    }
}
