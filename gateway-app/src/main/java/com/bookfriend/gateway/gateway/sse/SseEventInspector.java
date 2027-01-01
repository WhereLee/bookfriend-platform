package com.bookfriend.gateway.gateway.sse;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;

/** Fast-path inspection of relayed SSE events: only frames containing a usage object are parsed. */
public final class SseEventInspector {

    private static final byte[] USAGE_KEY = "\"usage\"".getBytes(StandardCharsets.US_ASCII);

    /** Upper bound for a single upstream usage field; anything outside 0..10M is treated as absent. */
    public static final long MAX_TOKEN_COUNT = 10_000_000L;

    private SseEventInspector() {}

    /**
     * True when the event's joined {@code data:} payload is exactly {@code [DONE]}. Substring
     * matching is unsafe: a content delta that literally contains "[DONE]" must not truncate the
     * stream or trigger an early settlement.
     */
    public static boolean isDoneMarker(byte[] raw) {
        String text = new String(raw, StandardCharsets.UTF_8);
        StringBuilder data = new StringBuilder();
        for (String line : text.split("\r\n|\r|\n")) {
            if (!line.startsWith("data:")) {
                continue;
            }
            if (data.length() > 0) {
                data.append('\n');
            }
            data.append(line.substring("data:".length()).trim());
        }
        return "[DONE]".equals(data.toString().trim());
    }

    /** Returns usage info when the raw event carries a usage object, otherwise {@code null}. */
    public static UsageFrame inspect(byte[] raw, ObjectMapper objectMapper) {
        if (!contains(raw, USAGE_KEY)) {
            return null;
        }
        String text = new String(raw, StandardCharsets.UTF_8);
        for (String line : text.split("\r\n|\r|\n")) {
            if (!line.startsWith("data:")) {
                continue;
            }
            String payload = line.substring("data:".length()).trim();
            if (payload.isEmpty() || "[DONE]".equals(payload)) {
                continue;
            }
            try {
                JsonNode node = objectMapper.readTree(payload);
                JsonNode usage = node.get("usage");
                if (usage == null || usage.isNull()) {
                    continue;
                }
                JsonNode prompt = usage.has("prompt_tokens") ? usage.get("prompt_tokens") : usage.get("input_tokens");
                JsonNode completion =
                        usage.has("completion_tokens") ? usage.get("completion_tokens") : usage.get("output_tokens");
                JsonNode choices = node.get("choices");
                boolean usageOnly = choices == null || !choices.isArray() || choices.isEmpty();
                return new UsageFrame(parseTokenCount(prompt), parseTokenCount(completion), usageOnly);
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                return null;
            }
        }
        return null;
    }

    /**
     * Parses one token count defensively: only non-negative integers within {@link #MAX_TOKEN_COUNT}
     * are accepted; negative, fractional, overflowing or absurd values return {@code null} so the
     * caller falls back to estimation instead of failing later in cost calculation.
     */
    public static Integer parseTokenCount(JsonNode node) {
        if (node == null || !node.isIntegralNumber() || !node.canConvertToLong()) {
            return null;
        }
        long value = node.asLong();
        if (value < 0 || value > MAX_TOKEN_COUNT) {
            return null;
        }
        return (int) value;
    }

    private static boolean contains(byte[] haystack, byte[] needle) {
        outer:
        for (int i = 0; i <= haystack.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return true;
        }
        return false;
    }

    /** Usage reported by an upstream frame; {@code usageOnly} marks an OpenAI usage-only chunk (empty choices). */
    public record UsageFrame(Integer promptTokens, Integer completionTokens, boolean usageOnly) {}
}
