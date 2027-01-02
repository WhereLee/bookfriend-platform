package com.bookfriend.gateway.config;

import jakarta.validation.constraints.Min;

/** Reader query endpoint limits ({@code bf.gateway.reader-query.*}). */
public class ReaderQuery {

    /** SUP-31: per-reader requests per minute across wallet/usage/notification query + CSV routes. */
    @Min(0)
    private int rateLimitPerMinute = 300;

    public int getRateLimitPerMinute() {
        return rateLimitPerMinute;
    }

    public void setRateLimitPerMinute(int rateLimitPerMinute) {
        this.rateLimitPerMinute = rateLimitPerMinute;
    }
}
