package com.bookfriend.gateway.common.crypto;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Component;

/**
 * AES-256-GCM keyring for upstream API keys. Ciphertext layout: 12-byte nonce || ciphertext+tag;
 * the key id ({@code kid}) is stored next to it so keys can be rotated.
 */
@Component
public class Keyring {

    private static final int NONCE_BYTES = 12;
    private static final int KEY_BYTES = 32;
    private static final int TAG_BITS = 128;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Map<String, SecretKey> keys;
    private final String activeKid;

    public Keyring(CryptoProperties properties) {
        Map<String, SecretKey> parsed = new LinkedHashMap<>();
        for (String entry : properties.getMasterKey().split(",")) {
            String trimmed = entry.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            int separator = trimmed.indexOf(':');
            if (separator <= 0 || separator == trimmed.length() - 1) {
                throw new IllegalStateException("bf.gateway.crypto.master-key entry must be kid:base64");
            }
            String kid = trimmed.substring(0, separator).trim();
            byte[] raw =
                    Base64.getDecoder().decode(trimmed.substring(separator + 1).trim());
            if (raw.length != KEY_BYTES) {
                throw new IllegalStateException("master key '" + kid + "' must decode to 32 bytes for AES-256");
            }
            if (parsed.put(kid, new SecretKeySpec(raw, "AES")) != null) {
                throw new IllegalStateException("duplicate master key id: " + kid);
            }
        }
        if (parsed.isEmpty()) {
            throw new IllegalStateException("bf.gateway.crypto.master-key must contain at least one key");
        }
        this.keys = Map.copyOf(parsed);
        this.activeKid = parsed.keySet().iterator().next();
    }

    public String activeKid() {
        return activeKid;
    }

    public EncryptedSecret encrypt(String plaintext) {
        byte[] nonce = new byte[NONCE_BYTES];
        RANDOM.nextBytes(nonce);
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, keys.get(activeKid), new GCMParameterSpec(TAG_BITS, nonce));
            cipher.updateAAD(activeKid.getBytes(StandardCharsets.UTF_8));
            byte[] sealed = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            byte[] payload = new byte[nonce.length + sealed.length];
            System.arraycopy(nonce, 0, payload, 0, nonce.length);
            System.arraycopy(sealed, 0, payload, nonce.length, sealed.length);
            return new EncryptedSecret(activeKid, payload);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES-GCM encryption failed", e);
        }
    }

    public String decrypt(String kid, byte[] payload) {
        SecretKey key = keys.get(kid);
        if (key == null) {
            throw new IllegalStateException("unknown master key id: " + kid);
        }
        if (payload == null || payload.length <= NONCE_BYTES) {
            throw new IllegalStateException("ciphertext too short");
        }
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, payload, 0, NONCE_BYTES));
            cipher.updateAAD(kid.getBytes(StandardCharsets.UTF_8));
            return new String(
                    cipher.doFinal(payload, NONCE_BYTES, payload.length - NONCE_BYTES), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES-GCM decryption failed for kid " + kid, e);
        }
    }

    /** Ciphertext paired with the key id required to open it. */
    public record EncryptedSecret(String kid, byte[] ciphertext) {}
}
