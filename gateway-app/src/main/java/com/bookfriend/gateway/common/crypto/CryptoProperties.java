package com.bookfriend.gateway.common.crypto;

import jakarta.validation.constraints.NotBlank;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Master-key material for envelope encryption of upstream credentials.
 *
 * <p>{@code masterKey} format: {@code kid:base64(32 bytes)} entries separated by commas; the first
 * entry is the active encryption key, the rest stay available for decryption during rotation.
 */
@Validated
@ConfigurationProperties(prefix = "bf.gateway.crypto")
public class CryptoProperties {

    @NotBlank
    private String masterKey;

    public String getMasterKey() {
        return masterKey;
    }

    public void setMasterKey(String masterKey) {
        this.masterKey = masterKey;
    }
}
