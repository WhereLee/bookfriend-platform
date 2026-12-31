package com.bookfriend.gateway.payment.channel;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

/** RSA2 (SHA256withRSA) canonicalisation, signing and verification for the VirtualPay merchant protocol. */
public final class VirtualPaySigner {

    private static final String ALGORITHM = "SHA256withRSA";

    private VirtualPaySigner() {}

    public static String canonical(Map<String, String> params) {
        return new TreeMap<>(params)
                .entrySet().stream()
                        .filter(entry -> entry.getKey() != null && entry.getValue() != null)
                        .filter(entry -> !entry.getValue().isEmpty())
                        .filter(entry -> !"sign".equals(entry.getKey()))
                        .filter(entry -> !"sign_type".equals(entry.getKey()))
                        .map(entry -> entry.getKey() + "=" + entry.getValue())
                        .collect(Collectors.joining("&"));
    }

    public static String sign(String content, PrivateKey privateKey) {
        try {
            Signature signature = Signature.getInstance(ALGORITHM);
            signature.initSign(privateKey);
            signature.update(content.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(signature.sign());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("RSA2 signing failed", e);
        }
    }

    public static boolean verify(String content, String signatureBase64, PublicKey publicKey) {
        if (signatureBase64 == null || signatureBase64.isBlank()) {
            return false;
        }
        try {
            Signature signature = Signature.getInstance(ALGORITHM);
            signature.initVerify(publicKey);
            signature.update(content.getBytes(StandardCharsets.UTF_8));
            return signature.verify(Base64.getDecoder().decode(signatureBase64));
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            return false;
        }
    }

    public static PrivateKey parsePrivateKey(String base64Der) {
        try {
            byte[] der = Base64.getDecoder().decode(strip(base64Der));
            return KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(der));
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new IllegalStateException("invalid merchant private key", e);
        }
    }

    public static PublicKey parsePublicKey(String base64Der) {
        try {
            byte[] der = Base64.getDecoder().decode(strip(base64Der));
            return KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(der));
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new IllegalStateException("invalid platform public key", e);
        }
    }

    /** Constant-time comparison for digests/checksums. */
    public static boolean constantTimeEquals(String expected, String actual) {
        if (expected == null || actual == null) {
            return false;
        }
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8), actual.getBytes(StandardCharsets.UTF_8));
    }

    private static String strip(String input) {
        if (input == null) {
            throw new IllegalArgumentException("key is null");
        }
        return input.replaceAll("-----BEGIN [A-Z ]+-----", "")
                .replaceAll("-----END [A-Z ]+-----", "")
                .replaceAll("\\s", "");
    }
}
