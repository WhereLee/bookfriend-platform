package com.bookfriend.foundation.mockpay.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "bookfriend.channel")
public class ChannelProperties {

    private String apiSecret = "";
    private String callbackSecret = "";
    private long maxSkewSeconds = 300;
    private String payUrlBase = "http://mock-payment:8091";
    private boolean testMode = false;
    private Callback callback = new Callback();
    private Refund refund = new Refund();
    private Nonce nonce = new Nonce();

    public String getApiSecret() {
        return apiSecret;
    }

    public void setApiSecret(String apiSecret) {
        this.apiSecret = apiSecret;
    }

    public String getCallbackSecret() {
        return callbackSecret;
    }

    public void setCallbackSecret(String callbackSecret) {
        this.callbackSecret = callbackSecret;
    }

    public long getMaxSkewSeconds() {
        return maxSkewSeconds;
    }

    public void setMaxSkewSeconds(long maxSkewSeconds) {
        this.maxSkewSeconds = maxSkewSeconds;
    }

    public String getPayUrlBase() {
        return payUrlBase;
    }

    public void setPayUrlBase(String payUrlBase) {
        this.payUrlBase = payUrlBase;
    }

    public boolean isTestMode() {
        return testMode;
    }

    public void setTestMode(boolean testMode) {
        this.testMode = testMode;
    }

    public Callback getCallback() {
        return callback;
    }

    public void setCallback(Callback callback) {
        this.callback = callback;
    }

    public Refund getRefund() {
        return refund;
    }

    public void setRefund(Refund refund) {
        this.refund = refund;
    }

    public Nonce getNonce() {
        return nonce;
    }

    public void setNonce(Nonce nonce) {
        this.nonce = nonce;
    }

    public static class Callback {

        private int batchSize = 50;
        private long leaseSeconds = 30;
        private int maxAttempts = 6;
        private long retryBaseMs = 1000;
        private long retryMaxMs = 30000;
        private long connectTimeoutMs = 2000;
        private long readTimeoutMs = 5000;

        public int getBatchSize() {
            return batchSize;
        }

        public void setBatchSize(int batchSize) {
            this.batchSize = batchSize;
        }

        public long getLeaseSeconds() {
            return leaseSeconds;
        }

        public void setLeaseSeconds(long leaseSeconds) {
            this.leaseSeconds = leaseSeconds;
        }

        public int getMaxAttempts() {
            return maxAttempts;
        }

        public void setMaxAttempts(int maxAttempts) {
            this.maxAttempts = maxAttempts;
        }

        public long getRetryBaseMs() {
            return retryBaseMs;
        }

        public void setRetryBaseMs(long retryBaseMs) {
            this.retryBaseMs = retryBaseMs;
        }

        public long getRetryMaxMs() {
            return retryMaxMs;
        }

        public void setRetryMaxMs(long retryMaxMs) {
            this.retryMaxMs = retryMaxMs;
        }

        public long getConnectTimeoutMs() {
            return connectTimeoutMs;
        }

        public void setConnectTimeoutMs(long connectTimeoutMs) {
            this.connectTimeoutMs = connectTimeoutMs;
        }

        public long getReadTimeoutMs() {
            return readTimeoutMs;
        }

        public void setReadTimeoutMs(long readTimeoutMs) {
            this.readTimeoutMs = readTimeoutMs;
        }
    }

    public static class Refund {

        private boolean autoComplete = true;
        private long completionDelayMs = 1000;

        public boolean isAutoComplete() {
            return autoComplete;
        }

        public void setAutoComplete(boolean autoComplete) {
            this.autoComplete = autoComplete;
        }

        public long getCompletionDelayMs() {
            return completionDelayMs;
        }

        public void setCompletionDelayMs(long completionDelayMs) {
            this.completionDelayMs = completionDelayMs;
        }
    }

    public static class Nonce {

        private long ttlSeconds = 600;

        public long getTtlSeconds() {
            return ttlSeconds;
        }

        public void setTtlSeconds(long ttlSeconds) {
            this.ttlSeconds = ttlSeconds;
        }
    }
}
