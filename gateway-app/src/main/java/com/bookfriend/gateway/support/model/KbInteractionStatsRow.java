package com.bookfriend.gateway.support.model;

/** Aggregated knowledge-base analytics used by GET /api/ops/support/metrics. */
public class KbInteractionStatsRow {

    private Integer searchCount;
    private Integer helpfulCount;
    private Integer unhelpfulCount;
    private Integer deflectedCount;

    public Integer getSearchCount() {
        return searchCount;
    }

    public void setSearchCount(Integer searchCount) {
        this.searchCount = searchCount;
    }

    public Integer getHelpfulCount() {
        return helpfulCount;
    }

    public void setHelpfulCount(Integer helpfulCount) {
        this.helpfulCount = helpfulCount;
    }

    public Integer getDeflectedCount() {
        return deflectedCount;
    }

    public void setDeflectedCount(Integer deflectedCount) {
        this.deflectedCount = deflectedCount;
    }

    public Integer getUnhelpfulCount() {
        return unhelpfulCount;
    }

    public void setUnhelpfulCount(Integer unhelpfulCount) {
        this.unhelpfulCount = unhelpfulCount;
    }
}
