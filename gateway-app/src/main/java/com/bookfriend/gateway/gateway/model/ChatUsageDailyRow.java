package com.bookfriend.gateway.gateway.model;

/** Per-day usage aggregate over a reader's chat requests (business-day formatted). */
public class ChatUsageDailyRow {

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
