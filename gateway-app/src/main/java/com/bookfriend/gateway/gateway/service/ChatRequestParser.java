package com.bookfriend.gateway.gateway.service;

import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;

/** Validates and parses an OpenAI chat-completions request body (extracted from ChatOrchestrator). */
final class ChatRequestParser {

    private static final int MAX_MODEL_LENGTH = 64;

    private ChatRequestParser() {}

    static ParsedRequest parse(ObjectMapper objectMapper, byte[] rawBody) {
        if (rawBody == null || rawBody.length == 0) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "请求体不能为空");
        }
        ObjectNode root;
        try {
            JsonNode node = objectMapper.readTree(rawBody);
            if (!(node instanceof ObjectNode objectNode)) {
                throw new ApiException(ErrorCode.INVALID_REQUEST, "请求体必须为 JSON 对象");
            }
            root = objectNode;
        } catch (IOException e) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "请求体不是合法 JSON");
        }
        JsonNode modelNode = root.get("model");
        if (modelNode == null || !modelNode.isTextual() || modelNode.asText().isBlank()) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "model 不能为空");
        }
        String model = modelNode.asText().trim();
        if (model.length() > MAX_MODEL_LENGTH) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "model 过长");
        }
        JsonNode messagesNode = root.get("messages");
        if (messagesNode == null || !messagesNode.isArray() || messagesNode.isEmpty()) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "messages 必须是非空数组");
        }
        JsonNode streamNode = root.get("stream");
        if (streamNode != null && !streamNode.isBoolean() && !streamNode.isNull()) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "stream 必须为布尔值");
        }
        boolean stream = streamNode != null && streamNode.asBoolean(false);
        Integer maxTokens = parseMaxTokens(root);
        boolean clientWantsUsage =
                stream && root.path("stream_options").path("include_usage").asBoolean(false);
        byte[] upstreamBody = rawBody;
        if (stream && !clientWantsUsage) {
            ObjectNode copy = root.deepCopy();
            JsonNode options = copy.get("stream_options");
            ObjectNode optionsObject =
                    options instanceof ObjectNode existing ? existing : copy.putObject("stream_options");
            optionsObject.put("include_usage", true);
            try {
                upstreamBody = objectMapper.writeValueAsBytes(copy);
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                throw new ApiException(ErrorCode.INVALID_REQUEST, "请求体无法序列化");
            }
        }
        return new ParsedRequest(model, stream, clientWantsUsage, upstreamBody, root, maxTokens);
    }

    private static Integer parseMaxTokens(ObjectNode root) {
        for (String field : new String[] {"max_completion_tokens", "max_tokens"}) {
            JsonNode node = root.get(field);
            if (node == null || node.isNull()) {
                continue;
            }
            if (!node.isIntegralNumber() || !node.canConvertToLong()) {
                throw new ApiException(ErrorCode.INVALID_REQUEST, field + " 必须为正整数");
            }
            long value = node.asLong();
            if (value <= 0 || value > 100_000_000L) {
                throw new ApiException(ErrorCode.INVALID_REQUEST, field + " 超出允许范围");
            }
            return (int) value;
        }
        return null;
    }

    record ParsedRequest(
            String model,
            boolean stream,
            boolean clientWantsUsage,
            byte[] upstreamBody,
            ObjectNode root,
            Integer maxTokens) {}
}
