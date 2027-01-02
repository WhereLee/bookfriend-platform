package com.bookfriend.gateway.config;

import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Admission limits applied per user ({@code bf.gateway.admission.*}). M2 uses these defaults for
 * every reader; M3 replaces them with the active subscription plan's limits.
 */
@Validated
@ConfigurationProperties(prefix = "bf.gateway.admission")
public class AdmissionProperties {

    @Min(1)
    private int rpmLimit = 60;

    @Min(1)
    private int tpmLimit = 100000;

    /**
     * MONEY-15: cap on the output-token reservation counted against TPM per request. The
     * reservation is {@code promptEstimate + min(max_tokens, cap)} so a default
     * {@code max_tokens=4096} no longer eats a whole minute's TPM budget (0 disables the cap).
     */
    @Min(0)
    private int tpmReserveMaxOutputTokens = 1024;

    @Min(1)
    private int maxConcurrency = 5;

    public int getRpmLimit() {
        return rpmLimit;
    }

    public void setRpmLimit(int rpmLimit) {
        this.rpmLimit = rpmLimit;
    }

    public int getTpmLimit() {
        return tpmLimit;
    }

    public void setTpmLimit(int tpmLimit) {
        this.tpmLimit = tpmLimit;
    }

    public int getMaxConcurrency() {
        return maxConcurrency;
    }

    public void setMaxConcurrency(int maxConcurrency) {
        this.maxConcurrency = maxConcurrency;
    }

    public int getTpmReserveMaxOutputTokens() {
        return tpmReserveMaxOutputTokens;
    }

    public void setTpmReserveMaxOutputTokens(int tpmReserveMaxOutputTokens) {
        this.tpmReserveMaxOutputTokens = tpmReserveMaxOutputTokens;
    }
}
