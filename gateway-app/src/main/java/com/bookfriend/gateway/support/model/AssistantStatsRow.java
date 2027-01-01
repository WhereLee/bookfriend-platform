package com.bookfriend.gateway.support.model;

/** Aggregated assistant run counters (provider/status/latency). */
public class AssistantStatsRow {

    private Integer totalRuns;
    private Integer draftRuns;
    private Integer okRuns;
    private Integer fallbackRuns;
    private Double avgLatencyMs;

    public Integer getTotalRuns() {
        return totalRuns;
    }

    public void setTotalRuns(Integer totalRuns) {
        this.totalRuns = totalRuns;
    }

    public Integer getDraftRuns() {
        return draftRuns;
    }

    public void setDraftRuns(Integer draftRuns) {
        this.draftRuns = draftRuns;
    }

    public Integer getOkRuns() {
        return okRuns;
    }

    public void setOkRuns(Integer okRuns) {
        this.okRuns = okRuns;
    }

    public Integer getFallbackRuns() {
        return fallbackRuns;
    }

    public void setFallbackRuns(Integer fallbackRuns) {
        this.fallbackRuns = fallbackRuns;
    }

    public Double getAvgLatencyMs() {
        return avgLatencyMs;
    }

    public void setAvgLatencyMs(Double avgLatencyMs) {
        this.avgLatencyMs = avgLatencyMs;
    }
}
