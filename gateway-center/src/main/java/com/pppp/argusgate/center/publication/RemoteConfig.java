package com.pppp.argusgate.center.publication;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** Remote configuration as read from the Nacos server; null content means the server has no value. */
public record RemoteConfig(String content, String md5) {

    public static RemoteConfig empty() {
        return new RemoteConfig(null, null);
    }

    public static RemoteConfig of(String content) {
        return content == null ? empty() : new RemoteConfig(content, md5(content));
    }

    public boolean emptyContent() {
        return content == null || content.isBlank();
    }

    public static String md5(String content) {
        try {
            MessageDigest digest = MessageDigest.getInstance("MD5");
            return HexFormat.of().formatHex(digest.digest(content.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("MD5 is required by Java 17");
        }
    }

    @Override
    public String toString() {
        return "RemoteConfig[empty=" + emptyContent() + ", md5=" + (md5 == null ? "-" : md5.substring(0, 8)) + "]";
    }
}
