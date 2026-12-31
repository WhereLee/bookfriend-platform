package com.bookfriend.virtualpay.crypto;

import com.bookfriend.virtualpay.config.VirtualPayProperties;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Component;

/**
 * AES-256-GCM sealing for platform private keys stored in {@code vp_platform_keys}. Layout:
 * 12-byte nonce || ciphertext+tag, AAD = kid.
 */
@Component
public class CryptoService {

    private static final int NONCE_BYTES = 12;
    private static final int KEY_BYTES = 32;
    private static final int TAG_BITS = 128;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final SecretKey key;
    private final String kid;

    public CryptoService(VirtualPayProperties properties) {
        String configured = properties.getAuth().getMasterKey();
        int separator = configured.indexOf(':');
        if (separator <= 0 || separator == configured.length() - 1) {
            throw new IllegalStateException("bf.virtualpay.auth.master-key must be kid:base64");
        }
        byte[] raw =
                Base64.getDecoder().decode(configured.substring(separator + 1).trim());
        if (raw.length != KEY_BYTES) {
            throw new IllegalStateException("virtualpay master key must decode to 32 bytes for AES-256");
        }
        this.kid = configured.substring(0, separator).trim();
        this.key = new SecretKeySpec(raw, "AES");
    }

    public Encrypted encrypt(String plaintext) {
        byte[] nonce = new byte[NONCE_BYTES];
        RANDOM.nextBytes(nonce);
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, nonce));
            cipher.updateAAD(kid.getBytes(StandardCharsets.UTF_8));
            byte[] sealed = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            byte[] payload = new byte[nonce.length + sealed.length];
            System.arraycopy(nonce, 0, payload, 0, nonce.length);
            System.arraycopy(sealed, 0, payload, nonce.length, sealed.length);
            return new Encrypted(kid, payload);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES-GCM encryption failed", e);
        }
    }

    public String decrypt(String keyId, byte[] payload) {
        if (!kid.equals(keyId)) {
            throw new IllegalStateException("unknown master key id: " + keyId);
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
            throw new IllegalStateException("AES-GCM decryption failed", e);
        }
    }

    public record Encrypted(String kid, byte[] ciphertext) {}
}
