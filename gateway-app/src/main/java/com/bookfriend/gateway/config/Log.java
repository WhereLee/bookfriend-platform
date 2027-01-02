package com.bookfriend.gateway.config;

import jakarta.validation.constraints.Min;

public class Log {
    @Min(1)
    private long slowSqlMs = 200;

    public long getSlowSqlMs() {
        return slowSqlMs;
    }

    public void setSlowSqlMs(long slowSqlMs) {
        this.slowSqlMs = slowSqlMs;
    }
}
