package com.bookfriend.gateway.config;

import jakarta.validation.constraints.Min;

public class Stream {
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
