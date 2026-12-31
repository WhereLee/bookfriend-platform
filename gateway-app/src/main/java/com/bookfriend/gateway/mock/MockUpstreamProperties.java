package com.bookfriend.gateway.mock;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/** Settings of the local controllable mock upstream ({@code bf.gateway.mock-upstream.*}). */
@Validated
@ConfigurationProperties(prefix = "bf.gateway.mock-upstream")
public class MockUpstreamProperties {

    @Min(0)
    private int port = 18090;

    @NotBlank
    private String apiKey = "mock-upstream-key";

    @Min(0)
    private int ttftMs = 0;

    @Min(0)
    private int chunkIntervalMs = 0;

    private boolean includeUsage = true;

    public int getPort() {
        return port;
    }

    public void setPort(int port) {
        this.port = port;
    }

    public String getApiKey() {
        return apiKey;
    }

    public void setApiKey(String apiKey) {
        this.apiKey = apiKey;
    }

    public int getTtftMs() {
        return ttftMs;
    }

    public void setTtftMs(int ttftMs) {
        this.ttftMs = ttftMs;
    }

    public int getChunkIntervalMs() {
        return chunkIntervalMs;
    }

    public void setChunkIntervalMs(int chunkIntervalMs) {
        this.chunkIntervalMs = chunkIntervalMs;
    }

    public boolean isIncludeUsage() {
        return includeUsage;
    }

    public void setIncludeUsage(boolean includeUsage) {
        this.includeUsage = includeUsage;
    }
}
