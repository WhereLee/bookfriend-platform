package com.bookfriend.gateway.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.util.ArrayList;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/** Gateway-level configuration bound from {@code bf.gateway.*}; fails fast on invalid values. */
@Validated
@ConfigurationProperties(prefix = "bf.gateway")
public class GatewayProperties {

    @NotBlank
    private String version = "dev";

    @NotBlank
    private String env = "local";

    @Valid
    @NotNull
    private final Openapi openapi = new Openapi();

    @Valid
    @NotNull
    private final Log log = new Log();

    @Valid
    @NotNull
    private final Stream stream = new Stream();

    @Valid
    @NotNull
    private final Limits limits = new Limits();

    @Valid
    @NotNull
    private final Billing billing = new Billing();

    @Valid
    @NotNull
    private final Cache cache = new Cache();

    @Valid
    @NotNull
    private final Jobs jobs = new Jobs();

    @Valid
    @NotNull
    private final Cors cors = new Cors();

    @Valid
    @NotNull
    private final Ops ops = new Ops();

    @Valid
    @NotNull
    private final Actuator actuator = new Actuator();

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

    public Openapi getOpenapi() {
        return openapi;
    }

    public Log getLog() {
        return log;
    }

    public Stream getStream() {
        return stream;
    }

    public Limits getLimits() {
        return limits;
    }

    public Billing getBilling() {
        return billing;
    }

    public Cache getCache() {
        return cache;
    }

    public Jobs getJobs() {
        return jobs;
    }

    public Cors getCors() {
        return cors;
    }

    public Ops getOps() {
        return ops;
    }

    public Actuator getActuator() {
        return actuator;
    }

    public static class Cors {
        /** Exact origins allowed to call the API cross-origin (no wildcard); empty = same-origin only. */
        private List<String> allowedOrigins = new ArrayList<>();

        public List<String> getAllowedOrigins() {
            return allowedOrigins;
        }

        public void setAllowedOrigins(List<String> allowedOrigins) {
            this.allowedOrigins = allowedOrigins == null ? new ArrayList<>() : allowedOrigins;
        }
    }

    public static class Ops {
        /** Upper bound for a single manual wallet adjustment (absolute value, micros). */
        @Min(1)
        private long maxAdjustmentMicros = 100_000_000L;

        /** Maximum configured unit price per million tokens (micros) accepted by pricing APIs. */
        @Min(1)
        private long maxPriceMicrosPerMillion = 1_000_000_000_000L;

        /** Host allowlist for upstream channel base URLs; exact hosts or {@code *.suffix} wildcards. */
        private List<String> upstreamAllowedHosts = new ArrayList<>(List.of("127.0.0.1", "localhost"));

        /** OPS-5: cumulative absolute adjustment volume allowed per business day across all operators. */
        @Min(1)
        private long dailyAdjustmentLimitMicros = 1_000_000_000L;

        /**
         * D2: adjustments with an absolute amount at or above this threshold need a second
         * operator approval (four-eyes). Defaults to half of the single-adjustment cap; 0 disables.
         */
        @Min(0)
        private long approvalThresholdMicros = 50_000_000L;

        public long getMaxAdjustmentMicros() {
            return maxAdjustmentMicros;
        }

        public void setMaxAdjustmentMicros(long maxAdjustmentMicros) {
            this.maxAdjustmentMicros = maxAdjustmentMicros;
        }

        public long getMaxPriceMicrosPerMillion() {
            return maxPriceMicrosPerMillion;
        }

        public void setMaxPriceMicrosPerMillion(long maxPriceMicrosPerMillion) {
            this.maxPriceMicrosPerMillion = maxPriceMicrosPerMillion;
        }

        public long getDailyAdjustmentLimitMicros() {
            return dailyAdjustmentLimitMicros;
        }

        public void setDailyAdjustmentLimitMicros(long dailyAdjustmentLimitMicros) {
            this.dailyAdjustmentLimitMicros = dailyAdjustmentLimitMicros;
        }

        public long getApprovalThresholdMicros() {
            return approvalThresholdMicros;
        }

        public void setApprovalThresholdMicros(long approvalThresholdMicros) {
            this.approvalThresholdMicros = approvalThresholdMicros;
        }

        public List<String> getUpstreamAllowedHosts() {
            return upstreamAllowedHosts;
        }

        public void setUpstreamAllowedHosts(List<String> upstreamAllowedHosts) {
            this.upstreamAllowedHosts = upstreamAllowedHosts == null ? new ArrayList<>() : upstreamAllowedHosts;
        }
    }

    public static class Actuator {
        /**
         * AUTH-8 / OPS-12: Prometheus and metrics endpoints are authenticated by default. Flip this
         * to true only when the scrape path is isolated (private network); never in production.
         */
        private boolean publicMetrics = false;

        public boolean isPublicMetrics() {
            return publicMetrics;
        }

        public void setPublicMetrics(boolean publicMetrics) {
            this.publicMetrics = publicMetrics;
        }
    }

    public static class Openapi {
        private boolean publicDocs = false;

        public boolean isPublicDocs() {
            return publicDocs;
        }

        public void setPublicDocs(boolean publicDocs) {
            this.publicDocs = publicDocs;
        }
    }

    public static class Log {
        @Min(1)
        private long slowSqlMs = 200;

        public long getSlowSqlMs() {
            return slowSqlMs;
        }

        public void setSlowSqlMs(long slowSqlMs) {
            this.slowSqlMs = slowSqlMs;
        }
    }

    public static class Stream {
        @Min(1)
        private int maxDurationSeconds = 900;

        @Min(1)
        private int heartbeatIntervalSeconds = 15;

        public int getMaxDurationSeconds() {
            return maxDurationSeconds;
        }

        public void setMaxDurationSeconds(int maxDurationSeconds) {
            this.maxDurationSeconds = maxDurationSeconds;
        }

        public int getHeartbeatIntervalSeconds() {
            return heartbeatIntervalSeconds;
        }

        public void setHeartbeatIntervalSeconds(int heartbeatIntervalSeconds) {
            this.heartbeatIntervalSeconds = heartbeatIntervalSeconds;
        }
    }

    public static class Limits {
        @Min(1024)
        private long requestBodyBytes = 2L * 1024 * 1024;

        public long getRequestBodyBytes() {
            return requestBodyBytes;
        }

        public void setRequestBodyBytes(long requestBodyBytes) {
            this.requestBodyBytes = requestBodyBytes;
        }
    }

    public static class Billing {
        @Min(60)
        private int holdTtlSeconds = 960;

        @Min(0)
        private long maxHoldMicros = 100_000_000L;

        @Valid
        @NotNull
        private final Renewal renewal = new Renewal();

        public Renewal getRenewal() {
            return renewal;
        }

        public int getHoldTtlSeconds() {
            return holdTtlSeconds;
        }

        public void setHoldTtlSeconds(int holdTtlSeconds) {
            this.holdTtlSeconds = holdTtlSeconds;
        }

        public long getMaxHoldMicros() {
            return maxHoldMicros;
        }

        public void setMaxHoldMicros(long maxHoldMicros) {
            this.maxHoldMicros = maxHoldMicros;
        }
    }

    public static class Renewal {
        @Min(1)
        private int graceHours = 72;

        @Min(1)
        private int reminderDays = 3;

        private List<Integer> retryOffsetsHours = new ArrayList<>(List.of(6, 24));

        public int getGraceHours() {
            return graceHours;
        }

        public void setGraceHours(int graceHours) {
            this.graceHours = graceHours;
        }

        public int getReminderDays() {
            return reminderDays;
        }

        public void setReminderDays(int reminderDays) {
            this.reminderDays = reminderDays;
        }

        public List<Integer> getRetryOffsetsHours() {
            return retryOffsetsHours;
        }

        public void setRetryOffsetsHours(List<Integer> retryOffsetsHours) {
            this.retryOffsetsHours = retryOffsetsHours == null ? new ArrayList<>() : retryOffsetsHours;
        }
    }

    public static class Cache {
        @Min(0)
        private long metadataTtlSeconds = 30;

        public long getMetadataTtlSeconds() {
            return metadataTtlSeconds;
        }

        public void setMetadataTtlSeconds(long metadataTtlSeconds) {
            this.metadataTtlSeconds = metadataTtlSeconds;
        }
    }

    public static class Jobs {
        private boolean holdSweepEnabled = true;
        private boolean subscriptionRenewalEnabled = true;

        @Min(1000)
        private long subscriptionRenewalIntervalMs = 300000;

        private boolean paymentRepairEnabled = true;

        @Min(1000)
        private long paymentRepairIntervalMs = 30000;

        private boolean paymentCloseEnabled = true;

        @Min(1000)
        private long paymentCloseIntervalMs = 60000;

        @Min(1000)
        private long holdSweepIntervalMs = 30000;

        @Min(1)
        private int holdSweepBatchSize = 100;

        private boolean reconciliationEnabled = true;

        @Min(1000)
        private long reconciliationIntervalMs = 300000;

        private boolean supportSlaEnabled = true;

        @Min(1000)
        private long supportSlaIntervalMs = 60000;

        public boolean isReconciliationEnabled() {
            return reconciliationEnabled;
        }

        public void setReconciliationEnabled(boolean reconciliationEnabled) {
            this.reconciliationEnabled = reconciliationEnabled;
        }

        public long getReconciliationIntervalMs() {
            return reconciliationIntervalMs;
        }

        public void setReconciliationIntervalMs(long reconciliationIntervalMs) {
            this.reconciliationIntervalMs = reconciliationIntervalMs;
        }

        public boolean isPaymentRepairEnabled() {
            return paymentRepairEnabled;
        }

        public void setPaymentRepairEnabled(boolean paymentRepairEnabled) {
            this.paymentRepairEnabled = paymentRepairEnabled;
        }

        public long getPaymentRepairIntervalMs() {
            return paymentRepairIntervalMs;
        }

        public void setPaymentRepairIntervalMs(long paymentRepairIntervalMs) {
            this.paymentRepairIntervalMs = paymentRepairIntervalMs;
        }

        public boolean isPaymentCloseEnabled() {
            return paymentCloseEnabled;
        }

        public void setPaymentCloseEnabled(boolean paymentCloseEnabled) {
            this.paymentCloseEnabled = paymentCloseEnabled;
        }

        public long getPaymentCloseIntervalMs() {
            return paymentCloseIntervalMs;
        }

        public void setPaymentCloseIntervalMs(long paymentCloseIntervalMs) {
            this.paymentCloseIntervalMs = paymentCloseIntervalMs;
        }

        public boolean isHoldSweepEnabled() {
            return holdSweepEnabled;
        }

        public void setHoldSweepEnabled(boolean holdSweepEnabled) {
            this.holdSweepEnabled = holdSweepEnabled;
        }

        public boolean isSubscriptionRenewalEnabled() {
            return subscriptionRenewalEnabled;
        }

        public void setSubscriptionRenewalEnabled(boolean subscriptionRenewalEnabled) {
            this.subscriptionRenewalEnabled = subscriptionRenewalEnabled;
        }

        public long getSubscriptionRenewalIntervalMs() {
            return subscriptionRenewalIntervalMs;
        }

        public void setSubscriptionRenewalIntervalMs(long subscriptionRenewalIntervalMs) {
            this.subscriptionRenewalIntervalMs = subscriptionRenewalIntervalMs;
        }

        public long getHoldSweepIntervalMs() {
            return holdSweepIntervalMs;
        }

        public void setHoldSweepIntervalMs(long holdSweepIntervalMs) {
            this.holdSweepIntervalMs = holdSweepIntervalMs;
        }

        public int getHoldSweepBatchSize() {
            return holdSweepBatchSize;
        }

        public void setHoldSweepBatchSize(int holdSweepBatchSize) {
            this.holdSweepBatchSize = holdSweepBatchSize;
        }

        public boolean isSupportSlaEnabled() {
            return supportSlaEnabled;
        }

        public void setSupportSlaEnabled(boolean supportSlaEnabled) {
            this.supportSlaEnabled = supportSlaEnabled;
        }

        public long getSupportSlaIntervalMs() {
            return supportSlaIntervalMs;
        }

        public void setSupportSlaIntervalMs(long supportSlaIntervalMs) {
            this.supportSlaIntervalMs = supportSlaIntervalMs;
        }
    }
}
