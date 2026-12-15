package com.bookfriend.foundation.mockpay.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bookfriend.foundation.common.payment.PaymentChannelProtocol;
import com.bookfriend.foundation.mockpay.domain.CallbackEventType;
import com.bookfriend.foundation.mockpay.service.CallbackPayloadBuilder.CallbackPayload;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class CallbackPayloadBuilderTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final LocalDateTime OCCURRED = LocalDateTime.of(2026, 12, 16, 5, 30, 0, 123_000_000);

    @Test
    void successPayloadIsCompactWithFixedFieldOrderAndUtcMillis() throws Exception {
        CallbackPayload payload = CallbackPayloadBuilder.build("MPEVT-fixed",
                CallbackEventType.PAYMENT_SUCCEEDED, "PAY-1", "MPTXN-1", 1000L, null, OCCURRED);
        String expected = "{\"eventId\":\"MPEVT-fixed\",\"eventType\":\"PAYMENT_SUCCEEDED\","
                + "\"paymentNo\":\"PAY-1\",\"externalTxnId\":\"MPTXN-1\",\"amountCents\":1000,"
                + "\"status\":\"SUCCESS\",\"reason\":null,\"occurredAt\":\"2026-12-16T05:30:00.123Z\"}";
        assertThat(payload.payloadJson()).isEqualTo(expected);
        assertThat(payload.status()).isEqualTo("SUCCESS");
        assertThat(payload.occurredAt()).isEqualTo("2026-12-16T05:30:00.123Z");
        assertThat(payload.payloadSha256()).isEqualTo(sha256(expected));
        assertThat(payload.payloadSha256()).isEqualTo(
                PaymentChannelProtocol.sha256Hex(expected.getBytes(StandardCharsets.UTF_8)));
        assertThat(JSON.readTree(payload.payloadJson()).path("occurredAt").asString())
                .isEqualTo("2026-12-16T05:30:00.123Z");
    }

    @Test
    void failedPayloadCarriesReasonAndEscapesJson() throws Exception {
        CallbackPayload payload = CallbackPayloadBuilder.build("MPEVT-fixed",
                CallbackEventType.PAYMENT_FAILED, "PAY-2", "MPFAIL-1", 2500L,
                "卡\"余额不足\"\n请重试", OCCURRED);
        assertThat(payload.eventType()).isEqualTo(CallbackEventType.PAYMENT_FAILED);
        assertThat(payload.status()).isEqualTo("FAILED");
        assertThat(payload.payloadJson())
                .startsWith("{\"eventId\":\"MPEVT-fixed\",\"eventType\":\"PAYMENT_FAILED\","
                        + "\"paymentNo\":\"PAY-2\",\"externalTxnId\":\"MPFAIL-1\",\"amountCents\":2500,"
                        + "\"status\":\"FAILED\",\"reason\":\"");
        var node = JSON.readTree(payload.payloadJson());
        assertThat(node.path("reason").asString()).isEqualTo("卡\"余额不足\"\n请重试");
        assertThat(node.path("occurredAt").asString()).isEqualTo("2026-12-16T05:30:00.123Z");
        assertThat(payload.payloadSha256()).isEqualTo(sha256(payload.payloadJson()));
    }

    @Test
    void generatedEventIdUsesMpevtPrefix() {
        CallbackPayload payload = CallbackPayloadBuilder.build(CallbackEventType.PAYMENT_SUCCEEDED,
                "PAY-3", "MPTXN-3", 1L, null, LocalDateTime.of(2026, 1, 1, 0, 0, 0));
        assertThat(payload.eventId()).startsWith("MPEVT-").hasSize(38);
        assertThat(payload.occurredAt()).isEqualTo("2026-01-01T00:00:00.000Z");
        assertThat(payload.payloadJson()).contains("\"reason\":null",
                "\"occurredAt\":\"2026-01-01T00:00:00.000Z\"");
    }

    @Test
    void rejectsInvalidArguments() {
        assertThatThrownBy(() -> CallbackPayloadBuilder.build("", CallbackEventType.PAYMENT_SUCCEEDED,
                "PAY-1", "MPTXN-1", 1L, null, OCCURRED))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CallbackPayloadBuilder.build("MPEVT-1", null,
                "PAY-1", "MPTXN-1", 1L, null, OCCURRED))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CallbackPayloadBuilder.build("MPEVT-1",
                CallbackEventType.PAYMENT_SUCCEEDED, " ", "MPTXN-1", 1L, null, OCCURRED))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CallbackPayloadBuilder.build("MPEVT-1",
                CallbackEventType.PAYMENT_SUCCEEDED, "PAY-1", null, 1L, null, OCCURRED))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CallbackPayloadBuilder.build("MPEVT-1",
                CallbackEventType.PAYMENT_SUCCEEDED, "PAY-1", "MPTXN-1", 1L, null, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static String sha256(String value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.UTF_8)));
    }
}
