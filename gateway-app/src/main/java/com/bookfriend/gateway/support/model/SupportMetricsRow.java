package com.bookfriend.gateway.support.model;

/** Aggregated ticket counters used by GET /api/ops/support/metrics. */
public class SupportMetricsRow {

    private Integer openCount;
    private Integer unclaimedCount;
    private Integer unclaimedOverdue;
    private Integer respondedCount;
    private Integer firstResponseMet;
    private Integer resolvedCount;
    private Integer resolveMet;
    private Integer everResolvedCount;
    private Integer reopenedCount;
    private Integer satisfiedCount;
    private Integer unsatisfiedCount;
    private Integer ratedCount;

    public Integer getOpenCount() {
        return openCount;
    }

    public void setOpenCount(Integer openCount) {
        this.openCount = openCount;
    }

    public Integer getUnclaimedCount() {
        return unclaimedCount;
    }

    public void setUnclaimedCount(Integer unclaimedCount) {
        this.unclaimedCount = unclaimedCount;
    }

    public Integer getUnclaimedOverdue() {
        return unclaimedOverdue;
    }

    public void setUnclaimedOverdue(Integer unclaimedOverdue) {
        this.unclaimedOverdue = unclaimedOverdue;
    }

    public Integer getRespondedCount() {
        return respondedCount;
    }

    public void setRespondedCount(Integer respondedCount) {
        this.respondedCount = respondedCount;
    }

    public Integer getFirstResponseMet() {
        return firstResponseMet;
    }

    public void setFirstResponseMet(Integer firstResponseMet) {
        this.firstResponseMet = firstResponseMet;
    }

    public Integer getResolvedCount() {
        return resolvedCount;
    }

    public void setResolvedCount(Integer resolvedCount) {
        this.resolvedCount = resolvedCount;
    }

    public Integer getResolveMet() {
        return resolveMet;
    }

    public void setResolveMet(Integer resolveMet) {
        this.resolveMet = resolveMet;
    }

    public Integer getReopenedCount() {
        return reopenedCount;
    }

    public void setReopenedCount(Integer reopenedCount) {
        this.reopenedCount = reopenedCount;
    }

    public Integer getSatisfiedCount() {
        return satisfiedCount;
    }

    public void setSatisfiedCount(Integer satisfiedCount) {
        this.satisfiedCount = satisfiedCount;
    }

    public Integer getUnsatisfiedCount() {
        return unsatisfiedCount;
    }

    public void setUnsatisfiedCount(Integer unsatisfiedCount) {
        this.unsatisfiedCount = unsatisfiedCount;
    }

    public Integer getRatedCount() {
        return ratedCount;
    }

    public void setRatedCount(Integer ratedCount) {
        this.ratedCount = ratedCount;
    }

    public Integer getEverResolvedCount() {
        return everResolvedCount;
    }

    public void setEverResolvedCount(Integer everResolvedCount) {
        this.everResolvedCount = everResolvedCount;
    }
}
