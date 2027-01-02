package com.bookfriend.gateway.config;

import jakarta.validation.constraints.Min;

public class Limits {
    @Min(1024)
    private long requestBodyBytes = 2L * 1024 * 1024;

    public long getRequestBodyBytes() {
        return requestBodyBytes;
    }

    public void setRequestBodyBytes(long requestBodyBytes) {
        this.requestBodyBytes = requestBodyBytes;
    }
}
