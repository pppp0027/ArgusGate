package com.pppp.argusgate.core.ratelimit;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;

import com.pppp.argusgate.model.route.RateLimitDimension;

/**
 * Collision-free bucket key. Route ID, dimension and dimension value are length-prefixed
 * before hashing so raw identity values never appear in Redis keys or logs.
 */
public final class RateLimitBucketKey {

    public static final String PREFIX = "argusgate:ratelimit:v1:";

    private RateLimitBucketKey() {
    }

    public static String from(String routeId, RateLimitDimension dimension, String dimensionValue) {
        Objects.requireNonNull(routeId, "routeId");
        Objects.requireNonNull(dimension, "dimension");
        MessageDigest digest = sha256();
        field(digest, "argusgate-ratelimit-v1");
        field(digest, routeId);
        field(digest, dimension.name());
        field(digest, dimensionValue == null ? "" : dimensionValue);
        return PREFIX + HexFormat.of().formatHex(digest.digest());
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
            throw new IllegalStateException("SHA-256 is required by Java 17", exception);
        }
    }
}
