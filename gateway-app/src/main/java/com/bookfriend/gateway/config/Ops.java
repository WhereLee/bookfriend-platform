package com.bookfriend.gateway.config;

import jakarta.validation.constraints.Min;
import java.util.ArrayList;
import java.util.List;

public class Ops {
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
