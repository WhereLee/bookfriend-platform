package com.bookfriend.gateway.aop;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * AUTH-7: shared audit masking used both when a snapshot is written and when audit rows are read
 * back. Credential-like fields are replaced with {@code ***}; nesting depth, string length and
 * array size are bounded so one audit row can never echo an unbounded payload.
 */
public final class AuditJsonMasker {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int MAX_DEPTH = 8;
    private static final int MAX_STRING = 400;
    private static final int MAX_ARRAY = 50;

    private AuditJsonMasker() {}

    /** Masks a JSON document; unparseable input collapses to {@code ***} instead of leaking raw text. */
    public static String mask(String json) {
        if (json == null || json.isBlank()) {
            return json;
        }
        try {
            JsonNode root = MAPPER.readTree(json);
            maskNode(root, 0);
            return MAPPER.writeValueAsString(root);
        } catch (Exception e) {
            return "\"***\"";
        }
    }

    public static void maskNode(JsonNode node, int depth) {
        if (node == null) {
            return;
        }
        if (depth > MAX_DEPTH) {
            if (node.isObject()) {
                ObjectNode object = (ObjectNode) node;
                List<String> fields = new ArrayList<>();
                object.fieldNames().forEachRemaining(fields::add);
                fields.forEach(field -> object.put(field, "***"));
            }
            return;
        }
        if (node.isObject()) {
            ObjectNode object = (ObjectNode) node;
            List<String> fields = new ArrayList<>();
            object.fieldNames().forEachRemaining(fields::add);
            for (String field : fields) {
                if (isSensitiveField(field)) {
                    object.put(field, "***");
                    continue;
                }
                JsonNode child = object.get(field);
                if (child != null && child.isTextual() && child.asText().length() > MAX_STRING) {
                    object.put(field, child.asText().substring(0, MAX_STRING) + "…");
                } else {
                    maskNode(child, depth + 1);
                }
            }
        } else if (node.isArray()) {
            ArrayNode array = (ArrayNode) node;
            while (array.size() > MAX_ARRAY) {
                array.remove(MAX_ARRAY);
            }
            for (JsonNode child : array) {
                maskNode(child, depth + 1);
            }
        }
    }

    public static boolean isSensitiveField(String field) {
        String lower = field.toLowerCase(Locale.ROOT);
        return lower.equals("key")
                || lower.contains("apikey")
                || lower.contains("privatekey")
                || lower.contains("secret")
                || lower.contains("password")
                || lower.equals("pwd")
                || lower.equals("passwd")
                || lower.contains("credential")
                || lower.equals("sign")
                || lower.equals("signature")
                || lower.contains("signature")
                || lower.equals("code")
                || lower.contains("verifycode")
                || lower.contains("verificationcode")
                || lower.contains("cookie")
                || lower.equals("authorization")
                || lower.endsWith("token")
                || lower.contains("tokenhash");
    }
}
