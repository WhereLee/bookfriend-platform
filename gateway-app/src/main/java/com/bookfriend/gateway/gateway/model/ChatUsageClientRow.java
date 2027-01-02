package com.bookfriend.gateway.gateway.model;

/** Per-client-feature usage aggregate over a reader's chat requests. */
public class ChatUsageClientRow {

    private String clientFeature;
    private long requests;
    private long failedRequests;
    private long costMicros;

    public String getClientFeature() {
        return clientFeature;
    }

    public void setClientFeature(String clientFeature) {
        this.clientFeature = clientFeature;
    }

    public long getRequests() {
        return requests;
    }

    public void setRequests(long requests) {
        this.requests = requests;
    }

    public long getFailedRequests() {
        return failedRequests;
    }

    public void setFailedRequests(long failedRequests) {
        this.failedRequests = failedRequests;
    }

    public long getCostMicros() {
        return costMicros;
    }

    public void setCostMicros(long costMicros) {
        this.costMicros = costMicros;
    }
}
