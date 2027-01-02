package com.bookfriend.gateway.payment;

import static org.assertj.core.api.Assertions.assertThat;

import com.bookfriend.gateway.payment.channel.ChannelBillChecksum;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/** PAY-13 / D4: canonical channel bill checksum verification. */
class ChannelBillChecksumTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final LocalDate BILL_DATE = LocalDate.of(2027, 1, 1);

    @Test
    void canonicalChecksumMatchesTheChannelSerializationAndRejectsTampering() throws Exception {
        String contentJson = "{\"billDate\":\"2027-01-01\",\"trades\":[{\"tradeNo\":\"vpt_1\",\"outTradeNo\":\"ord_1\","
                + "\"amountFen\":990,\"status\":\"PAID\",\"paidAt\":\"2027-01-01T01:02:03Z\","
                + "\"createdAt\":\"2027-01-01T01:00:00Z\",\"agreementNo\":null}],\"refunds\":[],"
                + "\"generatedAt\":\"2027-01-01T02:00:00Z\",\"checksum\":\"ignored\"}";
        String canonical = "{\"billDate\":\"2027-01-01\",\"trades\":[{\"tradeNo\":\"vpt_1\",\"outTradeNo\":\"ord_1\","
                + "\"amountFen\":990,\"status\":\"PAID\",\"paidAt\":\"2027-01-01T01:02:03Z\","
                + "\"createdAt\":\"2027-01-01T01:00:00Z\",\"agreementNo\":null}],\"refunds\":[]}";
        String expected = sha256Hex(canonical);
        JsonNode content = MAPPER.readTree(contentJson);

        assertThat(ChannelBillChecksum.compute(BILL_DATE, content.path("trades"), content.path("refunds"), MAPPER))
                .isEqualTo(expected);
        assertThat(ChannelBillChecksum.verify(BILL_DATE, content, expected, MAPPER))
                .isTrue();
        assertThat(ChannelBillChecksum.verify(BILL_DATE, content, expected.toUpperCase(), MAPPER))
                .isTrue();
        assertThat(ChannelBillChecksum.verify(BILL_DATE, content, "", MAPPER)).isFalse();
        JsonNode tampered = MAPPER.readTree(contentJson.replace("990", "991"));
        assertThat(ChannelBillChecksum.verify(BILL_DATE, tampered, expected, MAPPER))
                .isFalse();
    }

    private static String sha256Hex(String value) throws Exception {
        return HexFormat.of()
                .formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    }
}
