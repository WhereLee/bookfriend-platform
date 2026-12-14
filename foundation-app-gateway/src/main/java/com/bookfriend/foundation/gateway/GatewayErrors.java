package com.bookfriend.foundation.gateway;

import java.nio.charset.StandardCharsets;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

public final class GatewayErrors {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private GatewayErrors() {
    }

    public static String codeForStatus(int status) {
        return switch (status) {
            case 400, 418 -> "BAD_REQUEST";
            case 401 -> "UNAUTHORIZED";
            case 402 -> "INSUFFICIENT_CREDITS";
            case 403 -> "FORBIDDEN";
            case 404 -> "NOT_FOUND";
            case 409 -> "STATE_CONFLICT";
            case 410 -> "USE_COMMERCE_UPLOAD";
            case 413 -> "UPLOAD_TOO_LARGE";
            case 422 -> "VALIDATION_FAILED";
            case 429 -> "RATE_LIMITED";
            case 502 -> "UPSTREAM_ERROR";
            case 503 -> "UNAVAILABLE";
            case 504 -> "UPSTREAM_TIMEOUT";
            default -> status >= 500 ? "INTERNAL" : "BAD_REQUEST";
        };
    }

    public static String body(String code, String message, String detail, String requestId) {
        return "{\"code\":\"" + code + "\",\"message\":\"" + escape(message)
                + "\",\"detail\":\"" + escape(detail) + "\",\"request_id\":\"" + escape(requestId) + "\"}";
    }

    public static String wrap(int status, byte[] upstreamBody, String requestId) {
        String raw = new String(upstreamBody, StandardCharsets.UTF_8);
        if (declaresErrorCode(raw)) {
            return raw;
        }
        String detail = extractDetail(raw);
        return body(codeForStatus(status), messageFor(status), detail, requestId);
    }


    static boolean declaresErrorCode(String raw) {
        if (raw == null || raw.isBlank()) {
            return false;
        }
        try {
            JsonNode node = JSON.readTree(raw);
            return node != null && node.isObject() && node.has("code");
        } catch (RuntimeException notJson) {
            return false;
        }
    }

    static String extractDetail(String raw) {
        int marker = raw.indexOf("\"detail\"");
        if (marker < 0) {
            return raw.length() > 300 ? raw.substring(0, 300) : raw;
        }
        int colon = raw.indexOf(':', marker);
        int start = raw.indexOf('"', colon + 1);
        if (colon < 0 || start < 0) {
            return "";
        }
        StringBuilder value = new StringBuilder();
        for (int index = start + 1; index < raw.length(); index++) {
            char current = raw.charAt(index);
            if (current == '\\' && index + 1 < raw.length()) {
                value.append(raw.charAt(++index));
                continue;
            }
            if (current == '"') {
                break;
            }
            value.append(current);
        }
        return value.toString();
    }

    private static String messageFor(int status) {
        return switch (status) {
            case 401 -> "未认证";
            case 403 -> "无权限";
            case 404 -> "不存在";
            case 429 -> "请求过于频繁";
            default -> status >= 500 ? "上游服务错误" : "请求失败";
        };
    }

    private static String escape(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r");
    }
}
