package com.bookfriend.gateway.gateway.service;

import com.bookfriend.gateway.metering.service.CompletionEstimator;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** Stateless SSE byte/JSON helpers used by the chat relay (extracted from ChatOrchestrator). */
final class ChatSseSupport {

    private static final int MAX_ERROR_MESSAGE_LENGTH = 300;
    private static final byte[] CONTENT_MARKER = "\"content\"".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] ARGUMENTS_MARKER = "\"arguments\"".getBytes(StandardCharsets.US_ASCII);

    private ChatSseSupport() {}

    static void accumulateCompletion(ObjectMapper objectMapper, byte[] event, CompletionEstimator estimator) {
        if (!containsBytes(event, CONTENT_MARKER) && !containsBytes(event, ARGUMENTS_MARKER)) {
            return;
        }
        String payload = dataPayload(event);
        if (payload.isEmpty() || "[DONE]".equals(payload)) {
            return;
        }
        try {
            JsonNode root = objectMapper.readTree(payload);
            if (root == null) {
                return;
            }
            JsonNode choices = root.get("choices");
            if (choices == null || !choices.isArray()) {
                return;
            }
            for (JsonNode choice : choices) {
                JsonNode delta = choice.get("delta");
                if (delta == null || !delta.isObject()) {
                    continue;
                }
                JsonNode content = delta.get("content");
                if (content != null && content.isTextual()) {
                    estimator.add(content.asText());
                }
                JsonNode toolCalls = delta.get("tool_calls");
                if (toolCalls != null && toolCalls.isArray()) {
                    for (JsonNode call : toolCalls) {
                        JsonNode function = call.get("function");
                        if (function != null) {
                            JsonNode arguments = function.get("arguments");
                            if (arguments != null && arguments.isTextual()) {
                                estimator.add(arguments.asText());
                            }
                        }
                    }
                }
            }
        } catch (IOException e) {
            // malformed upstream event: bytes were already forwarded verbatim; estimation skips it
        }
    }

    /** Joins the {@code data:} payload lines of one raw SSE event (comment lines are ignored). */
    static String dataPayload(byte[] event) {
        String text = new String(event, StandardCharsets.UTF_8);
        StringBuilder payload = new StringBuilder();
        for (String line : text.split("\r\n|\r|\n")) {
            if (!line.startsWith("data:")) {
                continue;
            }
            if (payload.length() > 0) {
                payload.append('\n');
            }
            payload.append(line.substring("data:".length()).trim());
        }
        return payload.toString();
    }

    static String truncate(String value) {
        return value.length() <= MAX_ERROR_MESSAGE_LENGTH ? value : value.substring(0, MAX_ERROR_MESSAGE_LENGTH);
    }

    static boolean isRetryableStatus(int status) {
        return status == 429 || status >= 500;
    }

    static int parseRetryAfter(String header) {
        if (header == null || header.isBlank()) {
            return 1;
        }
        try {
            long seconds = Long.parseLong(header.trim());
            return (int) Math.max(1, Math.min(60, seconds));
        } catch (NumberFormatException e) {
            return 1;
        }
    }

    static int elapsedMs(long startedNanos) {
        return (int) ((System.nanoTime() - startedNanos) / 1_000_000L);
    }

    /** True when the raw SSE event contains a non-comment {@code data:} line. */
    static boolean containsDataLine(byte[] raw) {
        int index = 0;
        while (index < raw.length) {
            while (index < raw.length && (raw[index] == '\r' || raw[index] == '\n')) {
                index++;
            }
            int lineStart = index;
            while (index < raw.length && raw[index] != '\n' && raw[index] != '\r') {
                index++;
            }
            int length = index - lineStart;
            if (length == 0) {
                continue;
            }
            if (raw[lineStart] == ':') {
                continue;
            }
            return length >= 5
                    && raw[lineStart] == 'd'
                    && raw[lineStart + 1] == 'a'
                    && raw[lineStart + 2] == 't'
                    && raw[lineStart + 3] == 'a'
                    && raw[lineStart + 4] == ':';
        }
        return false;
    }

    static boolean containsBytes(byte[] haystack, byte[] needle) {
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
}
