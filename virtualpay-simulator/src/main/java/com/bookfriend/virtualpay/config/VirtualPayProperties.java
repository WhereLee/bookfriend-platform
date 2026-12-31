package com.bookfriend.virtualpay.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import java.util.ArrayList;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/** VirtualPay channel configuration ({@code bf.virtualpay.*}); fails fast on missing keys. */
@Validated
@ConfigurationProperties(prefix = "bf.virtualpay")
public class VirtualPayProperties {

    @NotBlank
    private String version = "dev";

    @NotBlank
    private String env = "local";

    @Valid
    @NotNull
    private final Auth auth = new Auth();

    @Valid
    @NotNull
    private final Notify notify = new Notify();

    @Valid
    @NotNull
    private final Refund refund = new Refund();

    @Valid
    @NotNull
    private final Cashier cashier = new Cashier();

    public String getVersion() {
        return version;
    }

    public void setVersion(String version) {
        this.version = version;
    }

    public String getEnv() {
        return env;
    }

    public void setEnv(String env) {
        this.env = env;
    }

    public Auth getAuth() {
        return auth;
    }

    public Notify getNotify() {
        return notify;
    }

    public Refund getRefund() {
        return refund;
    }

    public Cashier getCashier() {
        return cashier;
    }

    /** Merchant app onboarding and RSA2 key material. Keys are base64 DER (PKCS8 / X.509 SPKI). */
    public static class Auth {
        @NotBlank
        private String appId = "bf_gateway";

        @NotBlank
        private String merchantName = "BookFriend Gateway";

        @NotBlank
        private String merchantKid = "m1";

        @NotBlank
        private String merchantPublicKey;

        @NotBlank
        private String platformKid = "p1";

        @NotBlank
        private String platformPublicKey;

        @NotBlank
        private String platformPrivateKey;

        /** AES-256-GCM master key ({@code kid:base64(32B)}) protecting stored platform private keys. */
        @NotBlank
        private String masterKey;

        @NotBlank
        private String notifyAllowedHost = "127.0.0.1";

        @Min(10)
        private long timestampSkewSeconds = 300;

        @Min(60)
        private long nonceTtlSeconds = 600;

        public String getAppId() {
            return appId;
        }

        public void setAppId(String appId) {
            this.appId = appId;
        }

        public String getMerchantName() {
            return merchantName;
        }

        public void setMerchantName(String merchantName) {
            this.merchantName = merchantName;
        }

        public String getMerchantKid() {
            return merchantKid;
        }

        public void setMerchantKid(String merchantKid) {
            this.merchantKid = merchantKid;
        }

        public String getMerchantPublicKey() {
            return merchantPublicKey;
        }

        public void setMerchantPublicKey(String merchantPublicKey) {
            this.merchantPublicKey = merchantPublicKey;
        }

        public String getPlatformKid() {
            return platformKid;
        }

        public void setPlatformKid(String platformKid) {
            this.platformKid = platformKid;
        }

        public String getPlatformPublicKey() {
            return platformPublicKey;
        }

        public void setPlatformPublicKey(String platformPublicKey) {
            this.platformPublicKey = platformPublicKey;
        }

        public String getPlatformPrivateKey() {
            return platformPrivateKey;
        }

        public void setPlatformPrivateKey(String platformPrivateKey) {
            this.platformPrivateKey = platformPrivateKey;
        }

        public String getMasterKey() {
            return masterKey;
        }

        public void setMasterKey(String masterKey) {
            this.masterKey = masterKey;
        }

        public String getNotifyAllowedHost() {
            return notifyAllowedHost;
        }

        public void setNotifyAllowedHost(String notifyAllowedHost) {
            this.notifyAllowedHost = notifyAllowedHost;
        }

        public long getTimestampSkewSeconds() {
            return timestampSkewSeconds;
        }

        public void setTimestampSkewSeconds(long timestampSkewSeconds) {
            this.timestampSkewSeconds = timestampSkewSeconds;
        }

        public long getNonceTtlSeconds() {
            return nonceTtlSeconds;
        }

        public void setNonceTtlSeconds(long nonceTtlSeconds) {
            this.nonceTtlSeconds = nonceTtlSeconds;
        }
    }

    /** Callback delivery settings: backoff schedule (seconds) per attempt and worker cadence. */
    public static class Notify {
        private boolean enabled = true;

        @Min(50)
        private long intervalMs = 1000;

        @Min(1)
        private int batchSize = 50;

        @Min(1)
        private int maxAttempts = 10;

        @NotEmpty
        private List<Long> retryScheduleSeconds =
                new ArrayList<>(List.of(5L, 15L, 30L, 60L, 120L, 300L, 600L, 1800L, 3600L));

        @Min(100)
        private long connectTimeoutMs = 2000;

        @Min(100)
        private long requestTimeoutMs = 5000;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public long getIntervalMs() {
            return intervalMs;
        }

        public void setIntervalMs(long intervalMs) {
            this.intervalMs = intervalMs;
        }

        public int getBatchSize() {
            return batchSize;
        }

        public void setBatchSize(int batchSize) {
            this.batchSize = batchSize;
        }

        public int getMaxAttempts() {
            return maxAttempts;
        }

        public void setMaxAttempts(int maxAttempts) {
            this.maxAttempts = maxAttempts;
        }

        public List<Long> getRetryScheduleSeconds() {
            return retryScheduleSeconds;
        }

        public void setRetryScheduleSeconds(List<Long> retryScheduleSeconds) {
            this.retryScheduleSeconds = retryScheduleSeconds;
        }

        public long getConnectTimeoutMs() {
            return connectTimeoutMs;
        }

        public void setConnectTimeoutMs(long connectTimeoutMs) {
            this.connectTimeoutMs = connectTimeoutMs;
        }

        public long getRequestTimeoutMs() {
            return requestTimeoutMs;
        }

        public void setRequestTimeoutMs(long requestTimeoutMs) {
            this.requestTimeoutMs = requestTimeoutMs;
        }
    }

    /** Channel-side refund processing latency (PROCESSING -> SUCCESS). */
    public static class Refund {
        @Min(0)
        private long processDelayMs = 1000;

        public long getProcessDelayMs() {
            return processDelayMs;
        }

        public void setProcessDelayMs(long processDelayMs) {
            this.processDelayMs = processDelayMs;
        }
    }

    /** Cashier page settings. */
    public static class Cashier {
        @NotBlank
        private String baseUrl = "http://127.0.0.1:8090";

        @Min(60)
        private long nonceTtlSeconds = 900;

        public String getBaseUrl() {
            return baseUrl;
        }

        public void setBaseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
        }

        public long getNonceTtlSeconds() {
            return nonceTtlSeconds;
        }

        public void setNonceTtlSeconds(long nonceTtlSeconds) {
            this.nonceTtlSeconds = nonceTtlSeconds;
        }
    }
}
