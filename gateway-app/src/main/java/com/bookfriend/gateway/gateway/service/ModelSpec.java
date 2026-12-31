package com.bookfriend.gateway.gateway.service;

import java.time.Instant;

/**
 * Model capability metadata published under {@code /v1/models}.
 *
 * @param provider upstream provider that owns the model ({@code owned_by} in OpenAI terms)
 * @param created epoch seconds used for OpenAI's {@code created} field
 */
public record ModelSpec(
        String id, String displayName, int contextWindow, int maxOutputTokens, String provider, long created) {

    public static ModelSpec fromJson(
            com.fasterxml.jackson.databind.JsonNode node, String provider, Instant channelCreatedAt) {
        return new ModelSpec(
                node.path("id").asText(),
                node.path("display_name").asText(node.path("id").asText()),
                node.path("context_window").asInt(),
                node.path("max_output_tokens").asInt(),
                provider,
                channelCreatedAt == null ? 0L : channelCreatedAt.getEpochSecond());
    }
}
