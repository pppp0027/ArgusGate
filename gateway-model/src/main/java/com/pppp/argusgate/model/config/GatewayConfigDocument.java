package com.pppp.argusgate.model.config;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

import com.pppp.argusgate.model.auth.ApiKey;
import com.pppp.argusgate.model.route.Route;

/**
 * Immutable canonical configuration content with its content identity. The hashes describe the
 * canonical text only; the MD5 is not a baseline for overwriting a differently formatted remote
 * document, which must use the actual remote content MD5.
 */
public record GatewayConfigDocument(String content, String contentSha256, String contentMd5,
                                    int routeCount, int keyCount) {

    public GatewayConfigDocument {
        if (content == null || content.isBlank()) {
            throw new IllegalArgumentException("configuration document content must not be blank");
        }
        if (contentSha256 == null || !contentSha256.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("configuration document SHA-256 must be lowercase hexadecimal");
        }
        if (contentMd5 == null || !contentMd5.matches("[0-9a-f]{32}")) {
            throw new IllegalArgumentException("configuration document MD5 must be lowercase hexadecimal");
        }
        if (routeCount < 0 || keyCount < 0) {
            throw new IllegalArgumentException("configuration document counts must not be negative");
        }
    }

    public static GatewayConfigDocument from(GatewayConfigCandidate candidate) {
        return from(candidate, new GatewayConfigJsonCodec());
    }

    public static GatewayConfigDocument from(GatewayConfigCandidate candidate, GatewayConfigJsonCodec codec) {
        String content = codec.write(candidate);
        GatewayConfigCandidate reparsed = codec.parse(content);
        if (!codec.write(reparsed).equals(content)) {
            throw new IllegalStateException("canonical configuration output is not stable");
        }
        return new GatewayConfigDocument(content, sha256(content), md5(content),
                reparsed.routes().size(), reparsed.apiKeys().size());
    }

    public static String sha256(String content) {
        return hex(sha256Digest().digest(content.getBytes(StandardCharsets.UTF_8)));
    }

    public static String md5(String content) {
        return hex(md5Digest().digest(content.getBytes(StandardCharsets.UTF_8)));
    }

    public static String md5(byte[] content) {
        return hex(md5Digest().digest(content));
    }

    private static String hex(byte[] value) {
        return HexFormat.of().formatHex(value);
    }

    private static MessageDigest sha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is required by Java 17");
        }
    }

    private static MessageDigest md5Digest() {
        try {
            return MessageDigest.getInstance("MD5");
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("MD5 is required by Java 17");
        }
    }

    @Override
    public String toString() {
        return "GatewayConfigDocument[routes=" + routeCount + ", keys=" + keyCount
                + ", sha256=" + contentSha256.substring(0, 12) + "]";
    }
}
