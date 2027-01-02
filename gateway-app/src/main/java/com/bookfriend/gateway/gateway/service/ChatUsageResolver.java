package com.bookfriend.gateway.gateway.service;

import com.bookfriend.gateway.gateway.sse.SseEventInspector;
import com.bookfriend.gateway.metering.service.CompletionEstimator;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;

/** Usage resolution from upstream responses (extracted from ChatOrchestrator). */
final class ChatUsageResolver {

    private ChatUsageResolver() {}

    static ResolvedUsage resolveNonStreamUsage(ObjectMapper objectMapper, byte[] body, long promptEstimate) {
        Integer upstreamPrompt = null;
        Integer upstreamCompletion = null;
        CompletionEstimator estimator = new CompletionEstimator();
        try {
            JsonNode root = objectMapper.readTree(body);
            if (root != null) {
                JsonNode usage = root.get("usage");
                if (usage != null && usage.isObject()) {
                    JsonNode prompt =
                            usage.has("prompt_tokens") ? usage.get("prompt_tokens") : usage.get("input_tokens");
                    JsonNode completion = usage.has("completion_tokens")
                            ? usage.get("completion_tokens")
                            : usage.get("output_tokens");
                    upstreamPrompt = SseEventInspector.parseTokenCount(prompt);
                    upstreamCompletion = SseEventInspector.parseTokenCount(completion);
                }
                JsonNode choices = root.get("choices");
                if (choices != null && choices.isArray() && !choices.isEmpty()) {
                    JsonNode message = choices.get(0).get("message");
                    if (message != null && message.isObject()) {
                        JsonNode content = message.get("content");
                        if (content != null && content.isTextual()) {
                            estimator.add(content.asText());
                        }
                        JsonNode toolCalls = message.get("tool_calls");
                        if (toolCalls != null && toolCalls.isArray()) {
                            for (JsonNode call : toolCalls) {
                                JsonNode arguments = call.path("function").get("arguments");
                                if (arguments != null && arguments.isTextual()) {
                                    estimator.add(arguments.asText());
                                }
                            }
                        }
                    }
                }
            }
        } catch (IOException e) {
            // non-JSON upstream body: fall through to estimation with zero completion tokens
        }
        return combineUsage(upstreamPrompt, upstreamCompletion, promptEstimate, estimator.tokens());
    }

    static ResolvedUsage resolveStreamUsage(
            boolean upstreamUsageSeen,
            Integer upstreamPrompt,
            Integer upstreamCompletion,
            long promptEstimate,
            long completionEstimate) {
        if (!upstreamUsageSeen) {
            return new ResolvedUsage(promptEstimate, completionEstimate, ChatRequestRecorder.USAGE_SOURCE_ESTIMATED);
        }
        return combineUsage(upstreamPrompt, upstreamCompletion, promptEstimate, completionEstimate);
    }

    static ResolvedUsage combineUsage(
            Integer upstreamPrompt, Integer upstreamCompletion, long promptEstimate, long completionEstimate) {
        if (upstreamPrompt != null && upstreamCompletion != null) {
            return new ResolvedUsage(upstreamPrompt, upstreamCompletion, ChatRequestRecorder.USAGE_SOURCE_UPSTREAM);
        }
        long prompt = upstreamPrompt != null ? upstreamPrompt : promptEstimate;
        long completion = upstreamCompletion != null ? upstreamCompletion : completionEstimate;
        return new ResolvedUsage(prompt, completion, ChatRequestRecorder.USAGE_SOURCE_ESTIMATED);
    }

    static String extractErrorMessage(ObjectMapper objectMapper, String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            JsonNode node = objectMapper.readTree(body);
            JsonNode error = node == null ? null : node.get("error");
            String message = error != null && error.hasNonNull("message")
                    ? error.get("message").asText()
                    : node != null && node.hasNonNull("message")
                            ? node.get("message").asText()
                            : null;
            if (message == null || message.isBlank()) {
                return null;
            }
            return ChatSseSupport.truncate(message);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            return null;
        }
    }

    record ResolvedUsage(long promptTokens, long completionTokens, String usageSource) {}
}
