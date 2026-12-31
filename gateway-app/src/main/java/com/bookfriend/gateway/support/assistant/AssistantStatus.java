package com.bookfriend.gateway.support.assistant;

/** Whether the LLM provider is configured; the template provider is always available. */
public record AssistantStatus(String provider, boolean llmConfigured, boolean degraded, String model, String reason) {}
