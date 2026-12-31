package com.bookfriend.gateway.config;

import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/** Assistant settings ({@code bf.gateway.support.assistant.*}): template or pluggable LLM provider. */
@Validated
@ConfigurationProperties(prefix = "bf.gateway.support.assistant")
public class SupportAssistantProperties {

    /** {@code auto} (LLM when configured, otherwise template), {@code template} or {@code llm}. */
    private String provider = "auto";

    /** OpenAI-compatible base URL (e.g. https://host/v1); empty disables the LLM provider. */
    private String baseUrl = "";

    /** API key for the LLM provider; empty disables the LLM provider. */
    private String apiKey = "";

    /** Model name used for assistant generations. */
    private String model = "";

    @Min(100)
    private long timeoutMs = 4000;

    @Min(32)
    private int maxTokens = 400;

    public String getProvider() {
        return provider;
    }

    public void setProvider(String provider) {
        this.provider = provider;
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    public String getApiKey() {
        return apiKey;
    }

    public void setApiKey(String apiKey) {
        this.apiKey = apiKey;
    }

    public String getModel() {
        return model;
    }

    public void setModel(String model) {
        this.model = model;
    }

    public long getTimeoutMs() {
        return timeoutMs;
    }

    public void setTimeoutMs(long timeoutMs) {
        this.timeoutMs = timeoutMs;
    }

    public int getMaxTokens() {
        return maxTokens;
    }

    public void setMaxTokens(int maxTokens) {
        this.maxTokens = maxTokens;
    }
}
