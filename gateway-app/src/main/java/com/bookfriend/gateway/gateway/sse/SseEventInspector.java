package com.bookfriend.gateway.gateway.sse;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;

/** Fast-path inspection of relayed SSE events: only frames containing a usage object are parsed. */
public final class SseEventInspector {

    private static final byte[] USAGE_KEY = "\"usage\"".getBytes(StandardCharsets.US_ASCII);

    private static final byte[] DONE_MARKER = "[DONE]".getBytes(StandardCharsets.US_ASCII);

    private SseEventInspector() {}

    /** True when the raw event's data payload is the OpenAI stream terminator {@code [DONE]}. */
    public static boolean isDoneMarker(byte[] raw) {
        return contains(raw, DONE_MARKER);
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
                return new UsageFrame(
                        prompt != null && prompt.isNumber() ? prompt.asInt() : null,
                        completion != null && completion.isNumber() ? completion.asInt() : null,
                        usageOnly);
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                return null;
            }
        }
        return null;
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
