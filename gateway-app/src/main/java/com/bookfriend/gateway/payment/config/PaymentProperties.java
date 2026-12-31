package com.bookfriend.gateway.payment.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/** Payment gateway configuration ({@code bf.gateway.payment.*}); RSA2 keys fail fast when absent. */
@Validated
@ConfigurationProperties(prefix = "bf.gateway.payment")
public class PaymentProperties {

    private boolean enabled = true;

    @NotBlank
    private String channel = "virtualpay";

    /** Externally reachable gateway base URL used to build the channel notify URL. */
    @NotBlank
    private String publicBaseUrl = "http://127.0.0.1:8080";

    @Min(60)
    private int orderExpireSeconds = 1800;

    @Min(1)
    private int prepayRepairAfterSeconds = 60;

    @Min(1)
    private int payingQueryAfterSeconds = 60;

    @Min(1)
    private int refundQueryAfterSeconds = 30;

    @Valid
    @NotNull
    private final Virtualpay virtualpay = new Virtualpay();

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getChannel() {
        return channel;
    }

    public void setChannel(String channel) {
        this.channel = channel;
    }

    public String getPublicBaseUrl() {
        return publicBaseUrl;
    }

    public void setPublicBaseUrl(String publicBaseUrl) {
        this.publicBaseUrl = publicBaseUrl;
    }

    public int getOrderExpireSeconds() {
        return orderExpireSeconds;
    }

    public void setOrderExpireSeconds(int orderExpireSeconds) {
        this.orderExpireSeconds = orderExpireSeconds;
    }

    public int getPrepayRepairAfterSeconds() {
        return prepayRepairAfterSeconds;
    }

    public void setPrepayRepairAfterSeconds(int prepayRepairAfterSeconds) {
        this.prepayRepairAfterSeconds = prepayRepairAfterSeconds;
    }

    public int getPayingQueryAfterSeconds() {
        return payingQueryAfterSeconds;
    }

    public void setPayingQueryAfterSeconds(int payingQueryAfterSeconds) {
        this.payingQueryAfterSeconds = payingQueryAfterSeconds;
    }

    public int getRefundQueryAfterSeconds() {
        return refundQueryAfterSeconds;
    }

    public void setRefundQueryAfterSeconds(int refundQueryAfterSeconds) {
        this.refundQueryAfterSeconds = refundQueryAfterSeconds;
    }

    public Virtualpay getVirtualpay() {
        return virtualpay;
    }

    /** VirtualPay adapter settings: base URL, merchant app id and RSA2 key material. */
    public static class Virtualpay {

        @NotBlank
        private String baseUrl = "http://127.0.0.1:8090";

        @NotBlank
        private String appId = "bf_gateway";

        @NotBlank
        private String merchantKid = "m1";

        @NotBlank
        private String merchantPrivateKey;

        @NotBlank
        private String platformKid = "p1";

        @NotBlank
        private String platformPublicKey;

        @Min(100)
        private long connectTimeoutMs = 2000;

        @Min(100)
        private long readTimeoutMs = 5000;

        @Min(10)
        private long timestampSkewSeconds = 300;

        public String getBaseUrl() {
            return baseUrl;
        }

        public void setBaseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
        }

        public String getAppId() {
            return appId;
        }

        public void setAppId(String appId) {
            this.appId = appId;
        }

        public String getMerchantKid() {
            return merchantKid;
        }

        public void setMerchantKid(String merchantKid) {
            this.merchantKid = merchantKid;
        }

        public String getMerchantPrivateKey() {
            return merchantPrivateKey;
        }

        public void setMerchantPrivateKey(String merchantPrivateKey) {
            this.merchantPrivateKey = merchantPrivateKey;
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

        public long getTimestampSkewSeconds() {
            return timestampSkewSeconds;
        }

        public void setTimestampSkewSeconds(long timestampSkewSeconds) {
            this.timestampSkewSeconds = timestampSkewSeconds;
        }
    }
}
