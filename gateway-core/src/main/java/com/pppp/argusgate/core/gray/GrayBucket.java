package com.pppp.argusgate.core.gray;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Objects;

import com.pppp.argusgate.model.route.GrayKey;

/**
 * Deterministic bucketing for gray routing. The algorithm identifier, route ID, key type and key
 * value are length-prefixed in UTF-8, hashed with SHA-256, and the first four digest bytes are read
 * as an unsigned big-endian integer modulo 10000. The ratio and version names are deliberately not
 * inputs, so changing either preserves every key's bucket.
 */
public final class GrayBucket {

    static final int BUCKETS = 10_000;
    private static final String ALGORITHM = "argusgate-gray-v1";

    private GrayBucket() {
    }

    public static int bucket(String routeId, GrayKey key, String value) {
        Objects.requireNonNull(routeId, "routeId");
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(value, "value");
        MessageDigest digest = sha256();
        field(digest, ALGORITHM);
        field(digest, routeId);
        field(digest, key.name());
        field(digest, value);
        byte[] hash = digest.digest();
        long unsigned = ((long) (hash[0] & 0xff) << 24)
                | ((long) (hash[1] & 0xff) << 16)
                | ((long) (hash[2] & 0xff) << 8)
                | (hash[3] & 0xffL);
        return (int) (unsigned % BUCKETS);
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
}
