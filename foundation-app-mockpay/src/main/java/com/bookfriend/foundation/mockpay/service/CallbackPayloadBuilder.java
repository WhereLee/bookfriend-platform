package com.bookfriend.foundation.mockpay.service;

import com.bookfriend.foundation.common.payment.PaymentChannelProtocol;
import com.bookfriend.foundation.mockpay.domain.CallbackEventType;
import com.bookfriend.foundation.mockpay.support.ChannelTime;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import tools.jackson.databind.json.JsonMapper;

public final class CallbackPayloadBuilder {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private CallbackPayloadBuilder() {
    }

    public record CallbackPayload(
            String eventId,
            CallbackEventType eventType,
            String paymentNo,
            String externalTxnId,
            long amountCents,
            String status,
            String reason,
            String occurredAt,
            String payloadJson,
            String payloadSha256) {
    }

    public static CallbackPayload build(CallbackEventType eventType, String paymentNo,
                                        String externalTxnId, long amountCents, String reason,
                                        LocalDateTime occurredAt) {
        return build("MPEVT-" + UUID.randomUUID().toString().replace("-", ""), eventType,
                paymentNo, externalTxnId, amountCents, reason, occurredAt);
    }

    public static CallbackPayload build(String eventId, CallbackEventType eventType,
                                        String paymentNo, String externalTxnId, long amountCents,
                                        String reason, LocalDateTime occurredAt) {
        if (eventId == null || eventId.isBlank()) {
            throw new IllegalArgumentException("事件号不能为空");
        }
        if (eventType == null) {
            throw new IllegalArgumentException("事件类型不能为空");
        }
        if (paymentNo == null || paymentNo.isBlank()) {
            throw new IllegalArgumentException("支付单号不能为空");
        }
        if (externalTxnId == null || externalTxnId.isBlank()) {
            throw new IllegalArgumentException("渠道流水号不能为空");
        }
        if (occurredAt == null) {
            throw new IllegalArgumentException("发生时间不能为空");
        }
        String status = eventType == CallbackEventType.PAYMENT_SUCCEEDED ? "SUCCESS" : "FAILED";
        String occurred = ChannelTime.utcMillis(occurredAt);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("eventId", eventId);
        body.put("eventType", eventType.name());
        body.put("paymentNo", paymentNo);
        body.put("externalTxnId", externalTxnId);
        body.put("amountCents", amountCents);
        body.put("status", status);
        body.put("reason", reason);
        body.put("occurredAt", occurred);
        String payloadJson = JSON.writeValueAsString(body);
        String sha256 = PaymentChannelProtocol.sha256Hex(
                payloadJson.getBytes(StandardCharsets.UTF_8));
        return new CallbackPayload(eventId, eventType, paymentNo, externalTxnId, amountCents,
                status, reason, occurred, payloadJson, sha256);
    }
}
