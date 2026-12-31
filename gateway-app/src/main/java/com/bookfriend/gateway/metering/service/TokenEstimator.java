package com.bookfriend.gateway.metering.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Versioned token estimation rule (upper-bound strategy, architecture §7.3).
 *
 * <p>Rule {@code v1}: ASCII characters count 4:1 (rounded up), all other characters (including CJK)
 * count 1:1. Any rule change must bump {@link #VERSION} so historical estimates stay traceable.
 */
public final class TokenEstimator {

    public static final String VERSION = "v1";

    private TokenEstimator() {}

    /** Counts estimated tokens for a text fragment under rule v1. */
    public static long estimateText(String text) {
        if (text == null || text.isEmpty()) {
            return 0L;
        }
        long ascii = 0;
        long other = 0;
        for (int i = 0; i < text.length(); ) {
            int codePoint = text.codePointAt(i);
            int width = Character.charCount(codePoint);
            i += width;
            if (codePoint <= 0x7F) {
                ascii++;
            } else {
                other++;
            }
        }
        return (ascii + 3) / 4 + other;
    }

    /** Estimates prompt tokens from the serialized {@code messages} and optional {@code tools} JSON. */
    public static long estimatePrompt(JsonNode requestRoot, ObjectMapper objectMapper) {
        long total = 0L;
        JsonNode messages = requestRoot.get("messages");
        if (messages != null) {
            total += estimateText(writeJson(messages, objectMapper));
        }
        JsonNode tools = requestRoot.get("tools");
        if (tools != null && !tools.isNull()) {
            total += estimateText(writeJson(tools, objectMapper));
        }
        return total;
    }

    private static String writeJson(JsonNode node, ObjectMapper objectMapper) {
        try {
            return objectMapper.writeValueAsString(node);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("cannot serialize request fragment for estimation", e);
        }
    }
}
