package com.bookfriend.virtualpay.service;

import com.bookfriend.virtualpay.config.VirtualPayProperties;
import com.bookfriend.virtualpay.repo.NotifyTaskRepository;
import com.bookfriend.virtualpay.repo.VpRefund;
import com.bookfriend.virtualpay.repo.VpTrade;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.stereotype.Service;

/** Builds callback payloads and enqueues them in {@code vp_notify_tasks}. */
@Service
public class NotifyService {

    public static final String EVENT_TRADE_PAID = "TRADE_PAID";
    public static final String EVENT_TRADE_CLOSED = "TRADE_CLOSED";
    public static final String EVENT_REFUND_SUCCESS = "REFUND_SUCCESS";
    public static final String EVENT_REFUND_FAILED = "REFUND_FAILED";

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final HexFormat HEX = HexFormat.of();

    private final NotifyTaskRepository notifyTaskRepository;
    private final VirtualPayProperties properties;
    private final ObjectMapper objectMapper;

    public NotifyService(
            NotifyTaskRepository notifyTaskRepository, VirtualPayProperties properties, ObjectMapper objectMapper) {
        this.notifyTaskRepository = notifyTaskRepository;
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    public String enqueueTradePaid(VpTrade trade, Instant now) {
        Map<String, Object> payload = basePayload(EVENT_TRADE_PAID, trade, now);
        payload.put("amountFen", trade.amountFen());
        payload.put("status", VpTrade.PAID);
        if (trade.agreementNo() != null) {
            payload.put("agreementNo", trade.agreementNo());
        }
        return enqueue(payload, trade.tradeNo(), null, now);
    }

    public String enqueueTradeClosed(VpTrade trade, Instant now) {
        Map<String, Object> payload = basePayload(EVENT_TRADE_CLOSED, trade, now);
        payload.put("amountFen", trade.amountFen());
        payload.put("status", VpTrade.CLOSED);
        return enqueue(payload, trade.tradeNo(), null, now);
    }

    public String enqueueRefundSuccess(VpRefund refund, VpTrade trade, Instant now) {
        Map<String, Object> payload = basePayload(EVENT_REFUND_SUCCESS, trade, now);
        payload.put("refundNo", refund.refundNo());
        payload.put("outRefundNo", refund.outRefundNo());
        payload.put("refundAmountFen", refund.amountFen());
        payload.put("amountFen", trade.amountFen());
        payload.put("status", VpRefund.SUCCESS);
        return enqueue(payload, trade.tradeNo(), refund.refundNo(), now);
    }

    /** PAY-13: failure callback for injected / failed channel refunds. */
    public String enqueueRefundFailed(VpRefund refund, VpTrade trade, Instant now) {
        Map<String, Object> payload = basePayload(EVENT_REFUND_FAILED, trade, now);
        payload.put("refundNo", refund.refundNo());
        payload.put("outRefundNo", refund.outRefundNo());
        payload.put("refundAmountFen", refund.amountFen());
        payload.put("amountFen", trade.amountFen());
        payload.put("status", "FAILED");
        return enqueue(payload, trade.tradeNo(), refund.refundNo(), now);
    }

    private Map<String, Object> basePayload(String eventType, VpTrade trade, Instant now) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("notifyId", "vpnt_" + randomHex(12));
        payload.put("eventType", eventType);
        payload.put("tradeNo", trade.tradeNo());
        payload.put("outTradeNo", trade.outTradeNo());
        payload.put("occurredAt", now.toString());
        return payload;
    }

    private String enqueue(Map<String, Object> payload, String tradeNo, String refundNo, Instant now) {
        try {
            String json = objectMapper.writeValueAsString(payload);
            String notifyId = (String) payload.get("notifyId");
            notifyTaskRepository.insert(
                    notifyId,
                    (String) payload.get("eventType"),
                    tradeNo,
                    refundNo,
                    json,
                    properties.getNotify().getMaxAttempts(),
                    now);
            return notifyId;
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("cannot serialize callback payload", e);
        }
    }

    private static String randomHex(int bytes) {
        byte[] buffer = new byte[bytes];
        RANDOM.nextBytes(buffer);
        return HEX.formatHex(buffer);
    }
}
