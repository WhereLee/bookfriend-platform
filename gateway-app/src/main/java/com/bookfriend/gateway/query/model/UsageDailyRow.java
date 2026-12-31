package com.bookfriend.gateway.query.model;

/** Per-business-day usage aggregate (business timezone via minute offset). */
public class UsageDailyRow {
    private String day;
    private long requests;
    private long costMicros;

    public String getDay() {
        return day;
    }

    public void setDay(String day) {
        this.day = day;
    }

    public long getRequests() {
        return requests;
    }

    public void setRequests(long requests) {
        this.requests = requests;
    }

    public long getCostMicros() {
        return costMicros;
    }

    public void setCostMicros(long costMicros) {
        this.costMicros = costMicros;
    }
}
