package com.bookfriend.foundation.common;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;





public final class HmacSigner {

    private static final String HMAC_SHA256 = "HmacSHA256";
    private static final HexFormat HEX = HexFormat.of();

    private HmacSigner() {
    }

    public static String canonical(String method, String target, String timestamp, String nonce, byte[] body) {
        return String.join("\n",
                method.toUpperCase(),
                target,
                timestamp,
                nonce,
                sha256Hex(body));
    }

    public static String sign(String secret, String method, String target, String timestamp, String nonce, byte[] body) {
        return hmacHex(secret, canonical(method, target, timestamp, nonce, body)
                .getBytes(StandardCharsets.UTF_8));
    }


    public static String hmacHex(String secret, byte[] message) {
        try {
            Mac mac = Mac.getInstance(HMAC_SHA256);
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), HMAC_SHA256));
            return HEX.formatHex(mac.doFinal(message));
        } catch (Exception error) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", error);
        }
    }

    public static boolean verify(String secret, String method, String target, String timestamp,
                                 String nonce, byte[] body, String signature) {
        if (signature == null || signature.isEmpty()) {
            return false;
        }
        String expected = sign(secret, method, target, timestamp, nonce, body);
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                signature.getBytes(StandardCharsets.UTF_8));
    }

    private static String sha256Hex(byte[] body) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HEX.formatHex(digest.digest(body));
        } catch (Exception error) {
            throw new IllegalStateException("SHA-256 unavailable", error);
        }
    }
}
