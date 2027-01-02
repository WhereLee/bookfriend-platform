package com.bookfriend.gateway.config;

import jakarta.validation.constraints.Min;

public class Cache {
    @Min(0)
    private long metadataTtlSeconds = 30;

    public long getMetadataTtlSeconds() {
        return metadataTtlSeconds;
    }

    public void setMetadataTtlSeconds(long metadataTtlSeconds) {
        this.metadataTtlSeconds = metadataTtlSeconds;
    }
}
