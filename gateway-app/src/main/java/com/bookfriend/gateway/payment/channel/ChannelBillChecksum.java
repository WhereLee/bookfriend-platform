package com.bookfriend.gateway.payment.channel;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * PAY-13 / D4: verifies the channel daily bill checksum. The canonical form is the same
 * {@code {billDate, trades:[...], refunds:[...]}} structure the channel signs (SHA-256 hex,
 * fixed field order); a missing or mismatching checksum fails closed.
 */
public final class ChannelBillChecksum {

    private ChannelBillChecksum() {}

    public static String compute(LocalDate billDate, JsonNode trades, JsonNode refunds, ObjectMapper mapper) {
        Map<String, Object> canonical = new LinkedHashMap<>();
        canonical.put("billDate", billDate.toString());
        canonical.put("trades", tradesCanonical(trades));
        canonical.put("refunds", refundsCanonical(refunds));
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(mapper.writeValueAsString(canonical).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (JsonProcessingException | NoSuchAlgorithmException e) {
            throw new IllegalStateException("cannot compute channel bill checksum", e);
        }
    }

    public static boolean verify(LocalDate billDate, JsonNode content, String checksum, ObjectMapper mapper) {
        if (checksum == null || checksum.isBlank()) {
            return false;
        }
        String expected = compute(billDate, content.path("trades"), content.path("refunds"), mapper);
        String actual = checksum.trim().toLowerCase(Locale.ROOT);
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.US_ASCII), actual.getBytes(StandardCharsets.US_ASCII));
    }

    private static List<Map<String, Object>> tradesCanonical(JsonNode trades) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (JsonNode node : trades) {
            Map<String, Object> row = new LinkedHashMap<>();
            put(row, node, "tradeNo", false);
            put(row, node, "outTradeNo", false);
            put(row, node, "amountFen", true);
            put(row, node, "status", false);
            put(row, node, "paidAt", false);
            put(row, node, "createdAt", false);
            put(row, node, "agreementNo", false);
            rows.add(row);
        }
        return rows;
    }

    private static List<Map<String, Object>> refundsCanonical(JsonNode refunds) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (JsonNode node : refunds) {
            Map<String, Object> row = new LinkedHashMap<>();
            put(row, node, "refundNo", false);
            put(row, node, "outRefundNo", false);
            put(row, node, "tradeNo", false);
            put(row, node, "amountFen", true);
            put(row, node, "status", false);
            put(row, node, "createdAt", false);
            put(row, node, "finishedAt", false);
            rows.add(row);
        }
        return rows;
    }

    /** Mirrors the channel serializer exactly: absent fields stay absent, explicit nulls stay null. */
    private static void put(Map<String, Object> row, JsonNode node, String field, boolean asLong) {
        if (!node.has(field)) {
            return;
        }
        if (asLong) {
            row.put(field, node.get(field).asLong());
        } else {
            row.put(field, textOrNull(node, field));
        }
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }
}
